/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

import org.pentaho.di.core.logging.BufferLine;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LoggingBuffer;

/**
 * Reads one run's lines from Kettle's log buffer in pages of limited size (CWDI-230).
 * <p>
 * The buffer is shared by everything this Carte runs, and so are its line numbers: a run's lines have gaps between
 * them, and a position is a place in the whole buffer. The oldest lines drop out when the buffer is full or they are
 * too old. A page holds the run's own lines and those of its steps and sub-jobs, never the server's general lines. It
 * is read in slices and stops at the limit, so a huge log is never built in memory.
 */
final class RunLogReader {

  /** The most log text in one page, in UTF-8 bytes. */
  static final int MAX_BYTES = 256 * 1024;
  static final String CUT = " ... [line cut]";
  private static final int SLICE = 500;

  /**
   * @param text      the lines, each ending in a newline
   * @param nextLine  where to continue; 0 means from the end again
   * @param truncated lines are missing or may be: they left the buffer, or didn't fit in a page of the log's end
   * @param more      the page was full and there are lines to read at {@code nextLine} now
   */
  record Page( String text, int nextLine, boolean truncated, boolean more ) {
  }

  private final LoggingBuffer buffer;
  private final int maxBytes;

  RunLogReader( LoggingBuffer buffer, int maxBytes ) {
    this.buffer = buffer;
    this.maxBytes = maxBytes;
  }

  /**
   * @param channelId the run's log channel
   * @param since     when the run's channel was made, or null if unknown; used to tell whether its first lines are gone
   * @param fromLine  the {@code nextLine} of the previous page, or 0 for the end of the log
   */
  Page read( String channelId, Date since, int fromLine ) {
    int last = buffer.getLastBufferLineNr();
    Iterator<BufferLine> lines = buffer.getBufferIterator();
    if ( !lines.hasNext() || last == 0 ) {
      return new Page( "", fromLine, true, false );
    }
    BufferLine first = lines.next();
    int capped = cappedBelow( channelId );
    if ( fromLine > 0 ) {
      return forward( channelId, fromLine, Math.max( first.getNr(), capped ), last );
    }
    // The buffer still reaches back to before the run when its oldest line is older than the run, and the run's own
    // cap (KETTLE_MAX_LOG_LINES_PER_RUN, CWDI-650) took none of its lines.
    boolean complete = capped == 0
      && ( first.getNr() == 1 || since != null && first.getEvent().getTimeStamp() < since.getTime() );
    return end( channelId, first.getNr(), last, !complete );
  }

  /** The number below which the run's own cap took lines out, or 0 (also on a Kettle core without the cap). */
  private int cappedBelow( String channelId ) {
    try {
      return buffer.getRunCapFirstLineNr( channelId );
    } catch ( NoSuchMethodError olderKettle ) {
      return 0;
    }
  }

  /** The last lines that fit, in order. */
  private Page end( String channelId, int first, int last, boolean lost ) {
    Deque<String> kept = new ArrayDeque<>();
    int size = 0;
    for ( long hi = last; hi >= first; hi -= SLICE ) {
      List<KettleLoggingEvent> events = slice( channelId, Math.max( first, hi - SLICE + 1 ), hi );
      for ( int i = events.size() - 1; i >= 0; i-- ) {
        String line = format( events.get( i ) );
        int bytes = bytes( line );
        if ( size + bytes > maxBytes ) {
          if ( kept.isEmpty() ) {
            kept.addFirst( cut( line ) );
          }
          return new Page( String.join( "", kept ), last + 1, true, false );
        }
        kept.addFirst( line );
        size += bytes;
      }
    }
    return new Page( String.join( "", kept ), last + 1, lost, false );
  }

  /**
   * The lines from {@code from} on, as many as fit.
   *
   * @param first lines of the run before this one may have left the buffer
   */
  private Page forward( String channelId, int from, int first, int last ) {
    boolean lost = from < first;
    StringBuilder text = new StringBuilder();
    int size = 0;
    for ( long lo = Math.max( from, first ); lo <= last; lo += SLICE ) {
      long hi = Math.min( last, lo + SLICE - 1 );
      StringBuilder block = new StringBuilder();
      int blockSize = 0;
      for ( KettleLoggingEvent event : slice( channelId, lo, hi ) ) {
        String line = format( event );
        blockSize += bytes( line );
        if ( size + blockSize > maxBytes ) {
          break;
        }
        block.append( line );
      }
      if ( size + blockSize <= maxBytes ) {
        text.append( block );
        size += blockSize;
        continue;
      }
      // The page fills up inside this slice. The events don't carry their line number, so find it one by one.
      for ( long nr = lo; nr <= hi; nr++ ) {
        for ( KettleLoggingEvent event : slice( channelId, nr, nr ) ) {
          String line = format( event );
          int bytes = bytes( line );
          if ( size + bytes > maxBytes ) {
            boolean alone = size == 0; // a line too long for any page is cut, or the reader would never get past it
            int next = (int) ( alone ? nr + 1 : nr );
            return new Page( alone ? cut( line ) : text.toString(), next, lost || alone, next <= last );
          }
          text.append( line );
          size += bytes;
        }
      }
    }
    return new Page( text.toString(), Math.max( from, last + 1 ), lost, false );
  }

  private List<KettleLoggingEvent> slice( String channelId, long from, long to ) {
    return buffer.getLogBufferFromTo( channelId, false, (int) from, (int) to );
  }

  private String format( KettleLoggingEvent event ) {
    return buffer.getLayout().format( event ) + "\n";
  }

  private static int bytes( String s ) {
    return s.getBytes( StandardCharsets.UTF_8 ).length;
  }

  /** The start of a line that doesn't fit, at most 3 bytes a char so it surely fits, and no half surrogate pair. */
  private String cut( String line ) {
    return cut( line, maxBytes );
  }

  /** The start of a line too long for a page of {@code maxBytes}; also for the pages of {@link RunLogFile}. */
  static String cut( String line, int maxBytes ) {
    if ( line.endsWith( "\n" ) ) {
      line = line.substring( 0, line.length() - 1 );
    }
    int end = Math.min( line.length(), Math.max( 0, maxBytes / 3 - CUT.length() - 1 ) );
    if ( end > 0 && Character.isHighSurrogate( line.charAt( end - 1 ) ) ) {
      end--;
    }
    return line.substring( 0, end ) + CUT + "\n";
  }
}
