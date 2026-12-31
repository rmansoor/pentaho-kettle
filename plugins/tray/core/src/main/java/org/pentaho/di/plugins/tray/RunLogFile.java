/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;

import org.pentaho.di.core.logging.BufferLine;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogMessageInterface;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingRegistry;

/**
 * An ended run's log, copied out of Kettle's shared log buffer into a file (CWDI-645), so the buffer can let go of it
 * and Tray can still read all of it. Pages come out as {@link RunLogReader} gives them from the buffer: the same text,
 * the same line numbers (each line keeps its number in the buffer), the same {@code truncated} and {@code more}.
 * <p>
 * Two files per run, for this worker's user only: the text, and an index of 12 bytes a line (its number in the buffer
 * and where it starts in the text), so a page is found without reading the whole log.
 */
final class RunLogFile {

  private static final int ENTRY = Integer.BYTES + Long.BYTES;

  private final Path text;
  private final Path index;
  /** The oldest line in the whole buffer when the file was written: a page asked from before it has lost lines. */
  private final int bufferFirst;
  /** The newest line in the whole buffer when the file was written. */
  private final int last;
  /** Lines of the run's beginning had left the buffer already. */
  private final boolean lost;
  private final int count;
  private final long size;
  private final long writtenAt;

  private RunLogFile( Path text, Path index, int bufferFirst, int last, boolean lost, int count, long size,
                      long writtenAt ) {
    this.text = text;
    this.index = index;
    this.bufferFirst = bufferFirst;
    this.last = last;
    this.lost = lost;
    this.count = count;
    this.size = size;
    this.writtenAt = writtenAt;
  }

  /**
   * Copies the lines of a run (its channel and every channel below it) into {@code <folder>/<name>.log}.
   *
   * @param since when the run's channel was made, or null; tells whether its first lines had gone already
   */
  @SuppressWarnings( "deprecation" ) // the iterator is the only way to read lines with their numbers
  static RunLogFile write( Path folder, String name, LoggingBuffer buffer, String channelId, Date since, long now )
    throws IOException {
    Set<String> channels = new HashSet<>( LoggingRegistry.getInstance().getLogChannelChildren( channelId ) );
    Path text = folder.resolve( name + ".log" );
    Path index = folder.resolve( name + ".idx" );
    int last = buffer.getLastBufferLineNr();
    int first = 0;
    long firstAt = 0;
    int count = 0;
    long offset = 0;
    try ( OutputStream out = new BufferedOutputStream( create( text ), 64 * 1024 );
          DataOutputStream idx = new DataOutputStream( new BufferedOutputStream( create( index ), 16 * 1024 ) ) ) {
      Iterator<BufferLine> lines = buffer.getBufferIterator();
      while ( lines.hasNext() ) {
        BufferLine line = lines.next();
        if ( first == 0 ) {
          first = line.getNr();
          firstAt = line.getEvent().getTimeStamp();
        }
        if ( line.getNr() > last ) {
          break;
        }
        KettleLoggingEvent event = line.getEvent();
        if ( !( event.getMessage() instanceof LogMessageInterface m ) || !channels.contains( m.getLogChannelId() ) ) {
          continue;
        }
        byte[] bytes = ( buffer.getLayout().format( event ) + "\n" ).getBytes( StandardCharsets.UTF_8 );
        idx.writeInt( line.getNr() );
        idx.writeLong( offset );
        out.write( bytes );
        offset += bytes.length;
        count++;
      }
    } catch ( IOException | RuntimeException e ) {
      Files.deleteIfExists( text );
      Files.deleteIfExists( index );
      throw e;
    }
    // As RunLogReader: the buffer still reaches back to before the run when its oldest line is older than the run.
    boolean complete = first != 0 && ( first == 1 || since != null && firstAt < since.getTime() );
    return new RunLogFile( text, index, first, last, !complete, count, offset, now );
  }

  /** A new file for this worker's user only; one left over from before is replaced. */
  private static OutputStream create( Path file ) throws IOException {
    Files.deleteIfExists( file );
    try {
      Files.createFile( file, PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
    } catch ( UnsupportedOperationException notPosix ) {
      Files.createFile( file );
    }
    return Files.newOutputStream( file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING );
  }

  /** As {@link RunLogReader#read}, from the file. */
  RunLogReader.Page read( int fromLine, int maxBytes ) throws IOException {
    try ( RandomAccessFile idx = new RandomAccessFile( index.toFile(), "r" );
          RandomAccessFile txt = new RandomAccessFile( text.toFile(), "r" ) ) {
      return fromLine > 0 ? forward( idx, txt, fromLine, maxBytes ) : end( idx, txt, maxBytes );
    }
  }

  /** The last lines that fit. */
  private RunLogReader.Page end( RandomAccessFile idx, RandomAccessFile txt, int maxBytes ) throws IOException {
    if ( count == 0 ) {
      return new RunLogReader.Page( "", last + 1, lost, false );
    }
    // the first line from which the rest fits
    int lo = 0;
    int hi = count;
    while ( lo < hi ) {
      int mid = ( lo + hi ) >>> 1;
      if ( size - offset( idx, mid ) <= maxBytes ) {
        hi = mid;
      } else {
        lo = mid + 1;
      }
    }
    if ( lo == count ) {
      // the last line alone is too long for a page
      return new RunLogReader.Page( RunLogReader.cut( line( idx, txt, count - 1 ), maxBytes ), last + 1, true, false );
    }
    return new RunLogReader.Page( text( txt, offset( idx, lo ), size ), last + 1, lost || lo > 0, false );
  }

  /** The lines from {@code from} on, as many as fit. */
  private RunLogReader.Page forward( RandomAccessFile idx, RandomAccessFile txt, int from, int maxBytes )
    throws IOException {
    boolean gone = from < bufferFirst;
    // the first line at or after from
    int lo = 0;
    int hi = count;
    while ( lo < hi ) {
      int mid = ( lo + hi ) >>> 1;
      if ( nr( idx, mid ) >= from ) {
        hi = mid;
      } else {
        lo = mid + 1;
      }
    }
    int start = lo;
    if ( start == count ) {
      return new RunLogReader.Page( "", Math.max( from, last + 1 ), gone, false );
    }
    long begin = offset( idx, start );
    // the first line that no longer fits, after start
    lo = start;
    hi = count;
    while ( lo < hi ) {
      int mid = ( lo + hi + 1 ) >>> 1;
      if ( endOf( idx, mid ) - begin <= maxBytes ) {
        lo = mid;
      } else {
        hi = mid - 1;
      }
    }
    int end = lo; // lines start..end-1 fit
    if ( end == start ) {
      // a line too long for any page is cut, or the reader would never get past it
      int next = nr( idx, start ) + 1;
      return new RunLogReader.Page( RunLogReader.cut( line( idx, txt, start ), maxBytes ), next, true, next <= last );
    }
    String page = text( txt, begin, endOf( idx, end ) );
    if ( end == count ) {
      return new RunLogReader.Page( page, Math.max( from, last + 1 ), gone, false );
    }
    return new RunLogReader.Page( page, nr( idx, end ), gone, true );
  }

  /** Where the {@code n} lines from the first end: the start of line n, or the end of the text. */
  private long endOf( RandomAccessFile idx, int n ) throws IOException {
    return n >= count ? size : offset( idx, n );
  }

  private static int nr( RandomAccessFile idx, int i ) throws IOException {
    idx.seek( (long) i * ENTRY );
    return idx.readInt();
  }

  private static long offset( RandomAccessFile idx, int i ) throws IOException {
    idx.seek( (long) i * ENTRY + Integer.BYTES );
    return idx.readLong();
  }

  private String line( RandomAccessFile idx, RandomAccessFile txt, int i ) throws IOException {
    return text( txt, offset( idx, i ), endOf( idx, i + 1 ) );
  }

  private static String text( RandomAccessFile txt, long from, long to ) throws IOException {
    byte[] b = new byte[ (int) ( to - from ) ];
    txt.seek( from );
    txt.readFully( b );
    return new String( b, StandardCharsets.UTF_8 );
  }

  /** Bytes on disk: the text and its index. */
  long bytes() {
    return size + (long) count * ENTRY;
  }

  long writtenAt() {
    return writtenAt;
  }

  int lines() {
    return count;
  }

  boolean lostItsStart() {
    return lost;
  }

  void delete() {
    try {
      Files.deleteIfExists( text );
      Files.deleteIfExists( index );
    } catch ( IOException e ) {
      // the start-up clean-up takes it
    }
  }
}
