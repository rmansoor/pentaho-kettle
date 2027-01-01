/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.pentaho.di.core.logging.BufferLine;
import org.pentaho.di.core.logging.LogMessageInterface;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;

/**
 * The lines of runs that left Kettle's log buffer before their run ended (CWDI-657).
 * <p>
 * The buffer keeps its last lines only (50,000 on a worker, 5,000 by Kettle's default), so on a busy worker a run's
 * lines, or its whole log, can leave it before the run has ended and its log is written to a file (CWDI-645). The
 * buffer tells this class of each line it drops for its size or age; a thread appends the lines of each run to the
 * run's spill (the run Carte holds: the top transformation or job above the line's channel). The run's log file is
 * then written from the spill and the buffer together ({@link RunLogFile#writeAll}).
 * <p>
 * A spill is a file for this worker's user only: each line's number in the buffer, its length and its text as the log
 * shows it, in number order. The few lines that reach the thread out of order (two threads dropped lines at once) are
 * kept aside in memory and merged in order. A spill never grows past the worker's cap for log files, and the queue to
 * the thread holds {@link #QUEUE} lines; a line that finds either full is lost, and the run's log is then said to have
 * lost lines, as before.
 */
final class RunLogSpill {

  /** Lines waiting for the thread. */
  static final int QUEUE = 100_000;
  /** Lines out of order kept in memory per run. */
  static final int LATE = 10_000;

  /** One line of a spill. */
  record Line( int nr, byte[] text ) {
  }

  /** A run's spill. */
  static final class Spill {
    private final Path path;
    private int lastNr;
    private final List<Line> late = new ArrayList<>();
    private long bytes;
    private int lines;
    private boolean lost;
    private long touchedAt;
    /** Lines copied here that are still in the buffer: when the buffer drops them later, they are here already. */
    private final java.util.Set<Integer> copied = new java.util.HashSet<>();

    Spill( Path path ) {
      this.path = path;
    }

    Path path() {
      return path;
    }

    synchronized int lines() {
      return lines;
    }

    synchronized long bytes() {
      return bytes;
    }

    synchronized boolean lost() {
      return lost;
    }

    /** The lines that came out of order, in order. */
    synchronized List<Line> late() {
      List<Line> l = new ArrayList<>( late );
      l.sort( Comparator.comparingInt( Line::nr ) );
      return l;
    }

    synchronized boolean exists() {
      return lines > late.size();
    }

    void delete() {
      try {
        Files.deleteIfExists( path );
      } catch ( IOException e ) {
        // the start-up clean-up takes it
      }
    }
  }

  private final Path folder;
  private final long maxBytes;
  private final LongSupplier clock;
  private final Map<String, Spill> spills = new ConcurrentHashMap<>();
  /** Runs whose log was written: lines of theirs that arrive late are not kept again. */
  private final Map<String, Boolean> done = java.util.Collections.synchronizedMap( new LinkedHashMap<>() {
    @Override
    protected boolean removeEldestEntry( Map.Entry<String, Boolean> e ) {
      return size() > 100_000;
    }
  } );
  /** A line's channel → the channel of its run; cleared when large. */
  private final Map<String, String> roots = new ConcurrentHashMap<>();
  private final BlockingQueue<BufferLine> queue = new ArrayBlockingQueue<>( QUEUE );
  private final AtomicLong queued = new AtomicLong();
  private final AtomicLong handled = new AtomicLong();
  private volatile long lostAt;
  private volatile long tappedAt;
  private volatile LoggingBuffer tapped;
  private Thread writer;

  RunLogSpill( Path folder, long maxBytes, LongSupplier clock ) {
    this.folder = folder;
    this.maxBytes = maxBytes;
    this.clock = clock;
  }

  // ---- the tap ----

  /**
   * Hears of every line the buffer drops from now on, and starts the thread that keeps them.
   *
   * @return false on a Kettle core without the hook: nothing is kept, as before
   */
  synchronized boolean tap( LoggingBuffer buffer ) {
    try {
      buffer.setDropListener( this::dropped );
    } catch ( NoSuchMethodError olderKettle ) {
      return false;
    }
    tapped = buffer;
    tappedAt = clock.getAsLong();
    writer = new Thread( this::write, "tray-run-log-spill" );
    writer.setDaemon( true );
    writer.start();
    return true;
  }

  synchronized void untap() {
    LoggingBuffer buffer = tapped;
    tapped = null;
    if ( buffer != null ) {
      try {
        buffer.setDropListener( null );
      } catch ( NoSuchMethodError olderKettle ) {
        // never set
      }
    }
    if ( writer != null ) {
      writer.interrupt();
      writer = null;
    }
  }

  /** From the thread that logged: never blocks. */
  void dropped( BufferLine line ) {
    if ( queue.offer( line ) ) {
      queued.incrementAndGet();
    } else {
      lostAt = clock.getAsLong();
    }
  }

  private void write() {
    List<BufferLine> batch = new ArrayList<>( 4096 );
    while ( !Thread.currentThread().isInterrupted() ) {
      try {
        BufferLine first = queue.poll( 1, TimeUnit.SECONDS );
        if ( first == null ) {
          continue;
        }
        batch.add( first );
        queue.drainTo( batch, 16_383 );
        keep( batch );
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
      } catch ( RuntimeException | LinkageError e ) {
        lostAt = clock.getAsLong();
      } finally {
        handled.addAndGet( batch.size() );
        batch.clear();
        synchronized ( handled ) {
          handled.notifyAll();
        }
      }
    }
  }

  /** Waits, at most {@code ms}, until every line dropped until now is in its spill. */
  boolean flush( long ms ) {
    long target = queued.get();
    long until = System.currentTimeMillis() + ms;
    synchronized ( handled ) {
      while ( handled.get() < target ) {
        long left = until - System.currentTimeMillis();
        if ( left <= 0 || writer == null ) {
          return false;
        }
        try {
          handled.wait( Math.min( left, 50 ) );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
    }
    return true;
  }

  /** Appends lines to their runs' spills, the lines of each run in one write. */
  void keep( List<BufferLine> batch ) {
    LoggingBuffer buffer = tapped;
    Map<String, List<BufferLine>> byRun = new LinkedHashMap<>();
    for ( BufferLine line : batch ) {
      if ( !( line.getEvent().getMessage() instanceof LogMessageInterface m ) || m.getLogChannelId() == null ) {
        continue;
      }
      String root = rootOf( m.getLogChannelId() );
      if ( root != null && !done.containsKey( root ) ) {
        byRun.computeIfAbsent( root, r -> new ArrayList<>() ).add( line );
      }
    }
    for ( Map.Entry<String, List<BufferLine>> e : byRun.entrySet() ) {
      List<BufferLine> lines = e.getValue();
      lines.sort( Comparator.comparingInt( BufferLine::getNr ) );
      append( e.getKey(), lines, buffer );
    }
  }

  private void append( String root, List<BufferLine> lines, LoggingBuffer buffer ) {
    Spill spill = spills.computeIfAbsent( root, r -> new Spill( folder.resolve( EndedRuns.name( "spill/" + r )
      + ".spill" ) ) );
    synchronized ( spill ) {
      ByteArrayOutputStream batch = new ByteArrayOutputStream();
      DataOutputStream out = new DataOutputStream( batch );
      int last = spill.lastNr;
      int n = 0;
      try {
        for ( BufferLine line : lines ) {
          byte[] text = ( ( buffer == null ? new org.pentaho.di.core.logging.KettleLogLayout( true )
            : buffer.getLayout() ).format( line.getEvent() ) + "\n" ).getBytes( StandardCharsets.UTF_8 );
          if ( spill.bytes + batch.size() + text.length > maxBytes ) {
            spill.lost = true;
            break;
          }
          if ( spill.copied.remove( line.getNr() ) ) {
            continue; // kept with a job entry's children (CWDI-655)
          }
          if ( line.getNr() <= last ) {
            if ( spill.late.size() >= LATE ) {
              spill.lost = true;
            } else {
              spill.late.add( new Line( line.getNr(), text ) );
              spill.bytes += text.length;
              spill.lines++;
            }
            continue;
          }
          out.writeInt( line.getNr() );
          out.writeInt( text.length );
          out.write( text );
          last = line.getNr();
          n++;
        }
        if ( n > 0 ) {
          if ( !Files.exists( spill.path ) ) {
            create( spill.path );
          }
          try ( OutputStream file = new BufferedOutputStream( Files.newOutputStream( spill.path,
            StandardOpenOption.APPEND ), 64 * 1024 ) ) {
            batch.writeTo( file );
          }
        }
      } catch ( IOException | RuntimeException e ) {
        spill.lost = true;
        return;
      }
      spill.lastNr = last;
      spill.bytes += batch.size();
      spill.lines += n;
      spill.touchedAt = clock.getAsLong();
    }
  }

  /**
   * The channel of the run Carte holds that a channel belongs to: the top transformation or job above it in Kettle's
   * registry; null when the registry doesn't know the channel.
   */
  String rootOf( String channelId ) {
    String root = roots.get( channelId );
    if ( root != null ) {
      return root;
    }
    LoggingRegistry registry = LoggingRegistry.getInstance();
    LoggingObjectInterface at = registry.getLoggingObject( channelId );
    String top = null;
    for ( int depth = 0; at != null && depth < 1000; depth++ ) {
      if ( at.getObjectType() == LoggingObjectType.TRANS || at.getObjectType() == LoggingObjectType.JOB ) {
        top = at.getLogChannelId();
      }
      at = at.getParent();
    }
    if ( top != null ) {
      if ( roots.size() > 200_000 ) {
        roots.clear();
      }
      roots.put( channelId, top );
    }
    return top;
  }

  // ---- a job entry's children (CWDI-655) ----

  /**
   * Keeps the lines of a job entry's children before they leave the buffer ({@code KETTLE_DISCARD_CHILD_LOG}): every
   * line of the entry's run up to the children's last is appended to the run's spill, in order. The run's other lines
   * stay in the buffer; when the buffer drops them later they are not kept twice.
   *
   * @return false when they couldn't all be kept: the job then leaves them in the buffer
   */
  boolean keepChildren( org.pentaho.di.job.Job job, java.util.Set<String> channels ) {
    LoggingBuffer buffer = tapped;
    String root = job == null ? null : rootOf( job.getLogChannelId() );
    if ( buffer == null || root == null || !flush( 5_000 ) ) {
      return false; // the lines dropped until now come first
    }
    java.util.Set<String> ofRun = new java.util.HashSet<>( LoggingRegistry.getInstance().getLogChannelChildren( root ) );
    ofRun.addAll( channels );
    Spill spill = spills.computeIfAbsent( root, r -> new Spill( folder.resolve( EndedRuns.name( "spill/" + r )
      + ".spill" ) ) );
    synchronized ( spill ) {
      List<BufferLine> lines = new ArrayList<>();
      int upTo = 0;
      for ( java.util.Iterator<BufferLine> it = buffer.getBufferIterator(); it.hasNext(); ) {
        BufferLine line = it.next();
        if ( line.getEvent().getMessage() instanceof LogMessageInterface m && ofRun.contains( m.getLogChannelId() )
          && line.getNr() > spill.lastNr ) {
          lines.add( line );
          if ( channels.contains( m.getLogChannelId() ) ) {
            upTo = Math.max( upTo, line.getNr() );
          }
        }
      }
      if ( upTo == 0 ) {
        return true; // nothing of the children is in the buffer
      }
      List<BufferLine> keep = new ArrayList<>();
      List<Integer> stay = new ArrayList<>();
      for ( BufferLine line : lines ) {
        if ( line.getNr() <= upTo ) {
          keep.add( line );
          if ( !( line.getEvent().getMessage() instanceof LogMessageInterface m
            && channels.contains( m.getLogChannelId() ) ) ) {
            stay.add( line.getNr() );
          }
        }
      }
      boolean lostBefore = spill.lost;
      append( root, keep, buffer );
      if ( spill.lost && !lostBefore ) {
        return false;
      }
      spill.copied.addAll( stay );
      return true;
    }
  }

  // ---- for the run's log file ----

  /** The spill of a run, by its channel, or null. */
  Spill of( String root ) {
    return root == null ? null : spills.get( root );
  }

  /**
   * Whether every line of this run that left the buffer is in its spill: the tap was on before the run began, and no
   * line was lost since.
   */
  boolean whole( String root, Date since ) {
    if ( tapped == null || since == null || since.getTime() < tappedAt || lostAt >= since.getTime() ) {
      return false;
    }
    Spill spill = of( root );
    return spill == null || !spill.lost();
  }

  /** Forgets a run's spill and deletes it: its lines are in the run's log file now, or the run is gone. */
  void drop( String root ) {
    if ( root == null ) {
      return;
    }
    done.put( root, Boolean.TRUE );
    Spill spill = spills.remove( root );
    if ( spill != null ) {
      synchronized ( spill ) {
        spill.delete();
      }
    }
  }

  /** Deletes the spills nothing was added to since {@code before}: runs that left Carte without their log moved. */
  void expire( long before ) {
    for ( Map.Entry<String, Spill> e : spills.entrySet() ) {
      Spill spill = e.getValue();
      synchronized ( spill ) {
        if ( spill.touchedAt < before && spills.remove( e.getKey(), spill ) ) {
          spill.delete();
        }
      }
    }
  }

  /** What the spills take on disk. */
  long bytes() {
    long b = 0;
    for ( Spill s : spills.values() ) {
      b += s.bytes();
    }
    return b;
  }

  int count() {
    return spills.size();
  }

  /** The next line of a spill file, or null at its end. */
  static Line read( DataInputStream in ) throws IOException {
    int nr;
    try {
      nr = in.readInt();
    } catch ( EOFException end ) {
      return null;
    }
    byte[] text = new byte[ in.readInt() ];
    in.readFully( text );
    return new Line( nr, text );
  }

  private static void create( Path file ) throws IOException {
    try {
      Files.createFile( file, PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
    } catch ( UnsupportedOperationException notPosix ) {
      Files.createFile( file );
    }
  }
}
