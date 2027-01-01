/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LoggingBuffer;

/**
 * Streams a run's log lines to Tray for its kept log (CWDI-651), when the dispatch asked for it ({@code keepLog}).
 * <p>
 * Each line goes as the run's log file will have it: formatted by the buffer's layout, with its number in the log
 * buffer ({@code nr}) and the number of the run's line sent before it ({@code prev}), so Tray sees a lost push. Lines
 * go in number order: a line waits one pump (about half a second) so that lines logged at the same moment on other
 * threads can't overtake it. This never blocks a thread that logs: a line that still comes too late, or a full queue,
 * stops the stream, and the end says where ({@code gapFrom}); Tray then fetches the rest from the run's log file.
 * <p>
 * The end waits until the run's log file is written ({@link EndedRuns}), a few seconds after the run, and says the
 * number of its last line ({@code lastLine}): Tray has the whole log when it has that line.
 */
final class RunLogStream {

  /** What the worker tells Tray: it streams the lines of the logs Tray keeps. */
  static final String CAPABILITY = "log-stream";
  /** A line is cut to this many bytes, as Tray keeps it. */
  static final int MAX_LINE = 16 * 1024;
  static final String CUT = " [line truncated]";
  /** Lines waiting for their turn; more means the pusher can't keep up: the stream stops. */
  static final int MAX_PENDING = 20_000;
  /** How long the end waits for the run's log file; then Tray is told to fetch what may follow. */
  static final long END_WAIT_MS = 10_000;

  /** The streams of runs that ended, by {@link EndedRuns#key}, until their log file is written. */
  private static final Map<String, RunLogStream> ENDING = new ConcurrentHashMap<>();

  private final String key;
  private final RunEventPusher pusher;
  private final LoggingBuffer buffer;
  private final TreeMap<Integer, KettleLoggingEvent> pending = new TreeMap<>();
  private volatile RunEventAttacher.LogRelay relay;
  /** Lines numbered up to this were made before the last pump. */
  private int ripe;
  /** The last line sent. */
  private int lastSent;
  /** The last line taken to be sent: a line up to it heard now is too late. */
  private int taken;
  /** The run's last line heard. */
  private int lastHeard;
  /** The first line not sent, once the stream stopped. */
  private Integer gapFrom;
  private boolean done;
  private String state;

  RunLogStream( String key, RunEventPusher pusher, LoggingBuffer buffer ) {
    this.key = key;
    this.pusher = pusher;
    this.buffer = buffer;
    pusher.setLineSource( this::pump );
  }

  /** Whether this Kettle core numbers the lines it gives listeners (CWDI-651); without, nothing is streamed. */
  static boolean supported() {
    try {
      return new KettleLoggingEvent().getBufferLineNr() == 0;
    } catch ( LinkageError olderKettle ) {
      return false;
    }
  }

  void relay( RunEventAttacher.LogRelay relay ) {
    this.relay = relay;
  }

  /** The run's lines logged before its relay listened (while it was prepared); call once the relay listens. */
  void backfill( String rootChannelId ) {
    List<KettleLoggingEvent> before = buffer.getLogBufferFromTo( rootChannelId, false, 0, buffer.getLastBufferLineNr() );
    synchronized ( this ) {
      for ( KettleLoggingEvent e : before ) {
        int nr = e.getBufferLineNr();
        if ( nr > 0 ) {
          pending.putIfAbsent( nr, e );
          lastHeard = Math.max( lastHeard, nr );
        }
      }
    }
  }

  /** A line of the run, on the thread that logged it. */
  synchronized void heard( KettleLoggingEvent event ) {
    int nr = event.getBufferLineNr();
    if ( nr <= 0 || done ) {
      return;
    }
    lastHeard = Math.max( lastHeard, nr );
    if ( gapFrom != null ) {
      return;
    }
    if ( nr <= taken || pending.size() >= MAX_PENDING ) {
      stop( nr );
      return;
    }
    pending.putIfAbsent( nr, event );
  }

  /** On the pusher's thread before each push: the lines made before the last pump go to the pusher. */
  void pump() {
    List<KettleLoggingEvent> ready;
    synchronized ( this ) {
      ready = take( ripe );
      ripe = buffer.getLastBufferLineNr();
    }
    send( ready );
  }

  /** The run ended: the end waits for its log file, at most {@link #END_WAIT_MS}. */
  void ended( String state ) {
    synchronized ( this ) {
      this.state = state;
    }
    ENDING.put( key, this );
    pusher.later( () -> end( -1 ), END_WAIT_MS );
  }

  /** The run's log file is written, its last line is {@code lastLine} (-1: it couldn't be). */
  static void logWritten( String key, int lastLine ) {
    RunLogStream s = ENDING.remove( key );
    if ( s != null ) {
      s.pusher.onThread( () -> s.end( lastLine ) );
    }
  }

  /**
   * Sends the lines up to the file's last line, then the end.
   *
   * @param fileLastLine the file's last line, or -1 when unknown: Tray then fetches what may follow the last line sent
   */
  void end( int fileLastLine ) {
    RunEventAttacher.LogRelay r = relay;
    if ( r != null ) {
      r.stop();
    }
    List<KettleLoggingEvent> ready;
    synchronized ( this ) {
      if ( done ) {
        return;
      }
      done = true;
      ENDING.remove( key, this );
      ready = take( fileLastLine < 0 ? Integer.MAX_VALUE : fileLastLine );
    }
    send( ready );
    Map<String, Object> data = new LinkedHashMap<>();
    synchronized ( this ) {
      if ( fileLastLine >= 0 ) {
        data.put( "lastLine", fileLastLine );
      } else {
        data.put( "lastLine", lastSent );
        if ( gapFrom == null ) {
          gapFrom = lastSent + 1;
        }
      }
      if ( gapFrom != null ) {
        data.put( "gapFrom", gapFrom );
      }
    }
    pusher.finish( state == null ? "finished" : state, data );
  }

  // ------------------------------------------------------------------ internals

  /** Takes the pending lines up to {@code upTo}; they count as sent from here. Holds the lock. */
  private List<KettleLoggingEvent> take( int upTo ) {
    if ( gapFrom != null || pending.isEmpty() ) {
      return List.of();
    }
    NavigableMap<Integer, KettleLoggingEvent> head = pending.headMap( upTo, true );
    if ( head.isEmpty() ) {
      return List.of();
    }
    List<KettleLoggingEvent> out = new ArrayList<>( head.values() );
    taken = Math.max( taken, out.get( out.size() - 1 ).getBufferLineNr() );
    head.clear();
    return out;
  }

  /** Formats and queues lines taken in order; outside the lock, so logging threads don't wait for the layout. */
  private void send( List<KettleLoggingEvent> ready ) {
    for ( KettleLoggingEvent e : ready ) {
      int nr = e.getBufferLineNr();
      String text;
      try {
        text = cut( buffer.getLayout().format( e ) );
      } catch ( RuntimeException bad ) {
        text = "";
      }
      synchronized ( this ) {
        if ( gapFrom != null && nr >= gapFrom ) {
          return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put( "nr", nr );
        data.put( "prev", lastSent );
        data.put( "text", text );
        if ( !pusher.offerLine( data ) ) {
          stop( nr );
          return;
        }
        lastSent = nr;
      }
    }
  }

  /** Stops the stream: lines from {@code nr} on (and all waiting) are left to the log file. Holds the lock. */
  private void stop( int nr ) {
    int first = pending.isEmpty() ? nr : Math.min( nr, pending.firstKey() );
    gapFrom = gapFrom == null ? first : Math.min( gapFrom, first );
    pending.clear();
  }

  /** Cuts a line to {@link #MAX_LINE} bytes of UTF-8, marker included, never in a character. */
  static String cut( String line ) {
    byte[] b = line.getBytes( StandardCharsets.UTF_8 );
    if ( b.length <= MAX_LINE ) {
      return line;
    }
    int keep = MAX_LINE - CUT.getBytes( StandardCharsets.UTF_8 ).length;
    while ( keep > 0 && ( b[ keep ] & 0xC0 ) == 0x80 ) {
      keep--; // not in the middle of a character
    }
    return new String( b, 0, keep, StandardCharsets.UTF_8 ) + CUT;
  }
}
