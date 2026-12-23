/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 *******************************************************************************
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Handler;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.AppenderRef;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;

/**
 * Hides the texts of {@link RunMasks} in what doesn't go through Kettle's log: drivers and libraries that write to Java's
 * own logging (java.util.logging), to log4j directly, or to the console. Installed on workers that take runs of the
 * Pentaho Server only, next to {@link RunMasks#install()}.
 *
 * <p>While no run is going, every hook hands the output on as it is. A hook that fails while masking writes
 * {@link #WITHHELD} instead of the line, never the line itself. Out of reach: files a driver writes by itself (trace
 * files), output of native code, and a text written in pieces by different threads.
 */
final class OutputMasks {

  static final String WITHHELD = "[line withheld]";
  /** The most a console line is held back while waiting for its end. */
  static final int MAX_PENDING = 8192;

  private static volatile boolean installed;

  private OutputMasks() {
  }

  /** Puts the hooks in place: called once at start-up, and checked again whenever a run starts. */
  static synchronized void install() {
    installed = true;
    refresh();
  }

  /**
   * Puts back what was replaced since: a new log4j configuration, a new handler of Java's logging, another console
   * stream. Each hook on its own: one that can't be put in place doesn't keep the others out.
   */
  static synchronized void refresh() {
    if ( !installed ) {
      return;
    }
    try {
      consoles();
    } catch ( RuntimeException | LinkageError e ) {
      // the other hooks still go in
    }
    try {
      javaLogging();
    } catch ( RuntimeException | LinkageError e ) {
      // ditto
    }
    try {
      log4j();
    } catch ( RuntimeException | LinkageError e ) {
      // no log4j core here
    }
  }

  /** Writes what is still held back of console lines, masked while the texts of a run that ended are still known. */
  static void flushPending() {
    for ( Object o : new Object[] { System.out, System.err } ) {
      if ( o instanceof MaskedPrintStream p ) {
        p.masked.flushAll();
      }
    }
  }

  // ---- the console

  private static void consoles() {
    if ( !( System.out instanceof MaskedPrintStream ) ) {
      System.setOut( new MaskedPrintStream( System.out ) );
    }
    if ( !( System.err instanceof MaskedPrintStream ) ) {
      System.setErr( new MaskedPrintStream( System.err ) );
    }
  }

  /** A console stream whose lines are masked before they reach the one it replaced. */
  static final class MaskedPrintStream extends PrintStream {
    final MaskedOutput masked;

    MaskedPrintStream( PrintStream original ) {
      // Bytes go through as they are; the charset only has to be the same both ways, to find the texts.
      this( new MaskedOutput( original, Charset.defaultCharset() ), Charset.defaultCharset() );
    }

    private MaskedPrintStream( MaskedOutput out, Charset charset ) {
      super( out, false, charset );
      this.masked = out;
    }
  }

  /**
   * Holds each thread's text back until its line is complete, then writes it masked. A text split over several writes is
   * still found, as long as one thread writes it within one line.
   */
  static final class MaskedOutput extends OutputStream {
    private final PrintStream original;
    private final Charset charset;
    private final Map<Thread, ByteArrayOutputStream> pending = new ConcurrentHashMap<>();

    MaskedOutput( PrintStream original, Charset charset ) {
      this.original = original;
      this.charset = charset;
    }

    @Override
    public void write( int b ) {
      write( new byte[] { (byte) b }, 0, 1 );
    }

    @Override
    public void write( byte[] b, int off, int len ) {
      Thread me = Thread.currentThread();
      ByteArrayOutputStream held = pending.get( me );
      if ( held == null && RunMasks.none() ) {
        original.write( b, off, len );
        return;
      }
      if ( held == null ) {
        held = new ByteArrayOutputStream();
        pending.put( me, held );
      }
      synchronized ( held ) {
        int start = off;
        for ( int i = off; i < off + len; i++ ) {
          if ( b[ i ] == '\n' ) {
            held.write( b, start, i + 1 - start );
            start = i + 1;
            emit( held );
          }
        }
        held.write( b, start, off + len - start );
        if ( held.size() >= MAX_PENDING ) {
          emit( held );
        }
        if ( held.size() == 0 ) {
          pending.remove( me, held );
        } else {
          pending.put( me, held ); // flushAll may have taken it out meanwhile
        }
      }
    }

    @Override
    public void flush() {
      ByteArrayOutputStream held = pending.remove( Thread.currentThread() );
      if ( held != null ) {
        synchronized ( held ) {
          emit( held );
        }
      }
      original.flush();
    }

    void flushAll() {
      for ( Thread t : Set.copyOf( pending.keySet() ) ) {
        ByteArrayOutputStream held = pending.remove( t );
        if ( held != null ) {
          synchronized ( held ) {
            emit( held );
          }
        }
      }
      original.flush();
    }

    private void emit( ByteArrayOutputStream held ) {
      if ( held.size() == 0 ) {
        return;
      }
      byte[] out;
      try {
        String text = held.toString( charset );
        String masked = RunMasks.mask( text );
        out = masked.equals( text ) ? held.toByteArray() : masked.getBytes( charset );
      } catch ( RuntimeException | LinkageError | StackOverflowError e ) {
        out = ( WITHHELD + System.lineSeparator() ).getBytes( charset );
      }
      held.reset();
      original.write( out, 0, out.length );
      original.flush();
    }
  }

  // ---- java.util.logging

  private static final SimpleFormatter FORMATTER = new SimpleFormatter();

  private static void javaLogging() {
    LogManager manager = LogManager.getLogManager();
    Set<Handler> seen = Collections.newSetFromMap( new IdentityHashMap<>() );
    for ( String name : Collections.list( manager.getLoggerNames() ) ) {
      Logger logger = manager.getLogger( name );
      if ( logger == null ) {
        continue;
      }
      for ( Handler h : logger.getHandlers() ) {
        if ( seen.add( h ) && !( h.getFilter() instanceof JavaLoggingMask ) ) {
          h.setFilter( new JavaLoggingMask( h.getFilter() ) );
        }
      }
    }
  }

  /** On each handler: the record is masked before the handler formats it. Keeps the handler's own filter. */
  static final class JavaLoggingMask implements java.util.logging.Filter {
    private final java.util.logging.Filter inner;

    JavaLoggingMask( java.util.logging.Filter inner ) {
      this.inner = inner;
    }

    @Override
    public boolean isLoggable( LogRecord record ) {
      if ( inner != null && !inner.isLoggable( record ) ) {
        return false;
      }
      mask( record );
      return true;
    }

    static void mask( LogRecord record ) {
      if ( RunMasks.none() ) {
        return;
      }
      try {
        String text = FORMATTER.formatMessage( record );
        String masked = RunMasks.mask( text );
        if ( masked != null && !masked.equals( text ) ) {
          record.setMessage( masked );
          record.setParameters( null );
          record.setResourceBundle( null );
          record.setResourceBundleName( null );
        }
        Throwable thrown = record.getThrown();
        if ( thrown != null ) {
          record.setThrown( MaskedThrowable.of( thrown ) );
        }
      } catch ( RuntimeException | LinkageError | StackOverflowError e ) {
        record.setMessage( WITHHELD );
        record.setParameters( null );
        record.setResourceBundle( null );
        record.setResourceBundleName( null );
        record.setThrown( null );
      }
    }
  }

  // ---- log4j

  private static void log4j() {
    if ( !( org.apache.logging.log4j.LogManager.getContext( false ) instanceof LoggerContext context ) ) {
      return;
    }
    Configuration config = context.getConfiguration();
    boolean changed = false;
    java.util.List<LoggerConfig> all = new java.util.ArrayList<>( config.getLoggers().values() );
    if ( !all.contains( config.getRootLogger() ) ) {
      all.add( config.getRootLogger() );
    }
    for ( LoggerConfig logger : all ) {
      for ( Map.Entry<String, Appender> e : Map.copyOf( logger.getAppenders() ).entrySet() ) {
        if ( e.getValue() instanceof Log4jMask ) {
          continue;
        }
        AppenderRef ref = logger.getAppenderRefs().stream().filter( r -> r.getRef().equals( e.getKey() ) ).findFirst().orElse( null );
        Log4jMask mask = new Log4jMask( e.getValue() );
        mask.start();
        logger.removeAppender( e.getKey() );
        logger.addAppender( mask, ref == null ? null : ref.getLevel(), ref == null ? null : ref.getFilter() );
        changed = true;
      }
    }
    if ( changed ) {
      context.updateLoggers();
    }
  }

  /** In front of a log4j appender: it gets each event masked. Under the appender's own name. */
  static final class Log4jMask extends AbstractAppender {
    final Appender inner;

    Log4jMask( Appender inner ) {
      super( inner.getName(), null, null, true, Property.EMPTY_ARRAY );
      this.inner = inner;
    }

    @Override
    public void append( LogEvent event ) {
      inner.append( masked( event ) );
    }

    static LogEvent masked( LogEvent event ) {
      if ( RunMasks.none() ) {
        return event;
      }
      String text;
      String masked;
      Throwable thrown;
      Throwable maskedThrown;
      try {
        text = event.getMessage() == null ? null : event.getMessage().getFormattedMessage();
        masked = RunMasks.mask( text );
        thrown = event.getThrown();
        maskedThrown = thrown == null ? null : MaskedThrowable.of( thrown );
        if ( java.util.Objects.equals( text, masked ) && thrown == maskedThrown ) {
          return event;
        }
      } catch ( RuntimeException | LinkageError | StackOverflowError e ) {
        masked = WITHHELD;
        maskedThrown = null;
      }
      return rebuilt( event, masked, maskedThrown );
    }

    private static LogEvent rebuilt( LogEvent event, String message, Throwable thrown ) {
      // A new event, not a copy: a copy keeps the original exception's text for the layout.
      return Log4jLogEvent.newBuilder()
        .setLoggerName( event.getLoggerName() )
        .setLoggerFqcn( event.getLoggerFqcn() )
        .setLevel( event.getLevel() )
        .setMarker( event.getMarker() )
        .setMessage( new SimpleMessage( message ) )
        .setThrown( thrown )
        .setContextData( event.getContextData() == null ? null
          : new org.apache.logging.log4j.util.SortedArrayStringMap( event.getContextData() ) )
        .setContextStack( event.getContextStack() )
        .setThreadName( event.getThreadName() )
        .setThreadId( event.getThreadId() )
        .setThreadPriority( event.getThreadPriority() )
        .setSource( event.isIncludeLocation() ? event.getSource() : null )
        .setIncludeLocation( event.isIncludeLocation() )
        .setInstant( event.getInstant() )
        .setNanoTime( event.getNanoTime() )
        .setEndOfBatch( event.isEndOfBatch() )
        .build();
    }
  }

  // ---- exceptions

  /** An exception's text with the run's texts hidden, at every cause: same class name, stack and causes. */
  static final class MaskedThrowable extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String shown;

    private MaskedThrowable( String shown, Throwable original, Throwable cause ) {
      super( shown, cause, true, true );
      this.shown = shown;
      setStackTrace( original.getStackTrace() );
    }

    @Override
    public String toString() {
      return shown;
    }

    /** {@code t} itself when none of its texts has anything to hide. */
    static Throwable of( Throwable t ) {
      return needed( t, 0 ) ? copy( t, 0 ) : t;
    }

    private static boolean needed( Throwable t, int depth ) {
      if ( t == null || depth > 20 ) {
        return false;
      }
      String text = t.toString();
      if ( text != null && !text.equals( RunMasks.mask( text ) ) ) {
        return true;
      }
      for ( Throwable s : t.getSuppressed() ) {
        if ( needed( s, depth + 1 ) ) {
          return true;
        }
      }
      return t.getCause() != t && needed( t.getCause(), depth + 1 );
    }

    private static Throwable copy( Throwable t, int depth ) {
      if ( t == null || depth > 20 ) {
        return null;
      }
      Throwable cause = t.getCause() == t ? null : copy( t.getCause(), depth + 1 );
      MaskedThrowable m = new MaskedThrowable( RunMasks.mask( t.toString() ), t, cause );
      for ( Throwable s : t.getSuppressed() ) {
        m.addSuppressed( copy( s, depth + 1 ) );
      }
      return m;
    }
  }
}
