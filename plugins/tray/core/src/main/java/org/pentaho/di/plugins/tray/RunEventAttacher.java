/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.util.LinkedHashMap;
import java.util.Map;

import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.KettleLoggingEventListener;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobEntryListener;
import org.pentaho.di.job.JobListener;
import org.pentaho.di.job.entry.JobEntryCopy;
import org.pentaho.di.job.entry.JobEntryInterface;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransAdapter;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepListener;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaDataCombi;

/**
 * Feeds a dispatched transformation's or job's events into its {@link RunEventPusher} (CWDI-209):
 * <ul>
 *   <li>{@code status}: running when it starts, and its final state;</li>
 *   <li>{@code metrics}: each step's row counts when it becomes active and when it finishes;</li>
 *   <li>{@code log}: the run's log lines (its own channel and its steps', entries' and sub-runs'), except those at the
 *       Rowlevel log level, where steps write row contents;</li>
 *   <li>{@code error}: a step that finished with errors, or a job entry that failed;</li>
 *   <li>{@code end}: once, when it finishes ({@link RunEventPusher#finish});</li>
 *   <li>{@code logline}: when Tray keeps the run's log (CWDI-651), every line of it, Rowlevel included, for Tray to keep
 *       from the stream ({@link RunLogStream}); the end then waits for the run's log file.</li>
 * </ul>
 * Rows are never sent. Attach after {@code prepareExecution} (a transformation's steps exist from then) and before
 * the run starts; if it doesn't start, call the returned {@link Detach}.
 */
public final class RunEventAttacher {

  /** A log message is at most this long in an event; Tray refuses events over 16 KiB. */
  static final int MAX_MESSAGE = 4_000;
  /** How far up the logging tree a channel may be from the run's. */
  private static final int MAX_DEPTH = 50;

  /** Undoes an attach, for a run that didn't start: stops the log relay and closes the pusher. */
  public interface Detach {
    void detach();
  }

  private RunEventAttacher() {
  }

  public static Detach attach( Trans trans, RunEventPusher pusher ) {
    return attach( trans, pusher, null );
  }

  /** @param streamKey the run's {@link EndedRuns#key} when Tray keeps its log and wants its lines, else null */
  public static Detach attach( Trans trans, RunEventPusher pusher, String streamKey ) {
    RunLogStream stream = stream( streamKey, pusher );
    LogRelay relay = LogRelay.start( trans.getLogChannelId(), pusher, stream );
    if ( trans.getSteps() != null ) {
      for ( StepMetaDataCombi combi : trans.getSteps() ) {
        attachStep( combi, pusher );
      }
    }
    trans.addTransListener( new TransAdapter() {
      @Override
      public void transStarted( Trans t ) {
        pusher.enqueue( "status", run(), Map.of( "state", "running" ) );
      }

      @Override
      public void transFinished( Trans t ) {
        String state = t.isStopped() ? "stopped" : t.getErrors() > 0 ? "failed" : "finished";
        pusher.enqueue( "status", run(), Map.of( "state", state, "errors", t.getErrors() ) );
        end( relay, stream, pusher, state );
      }
    } );
    return () -> {
      relay.stop();
      pusher.close();
    };
  }

  public static Detach attach( Job job, RunEventPusher pusher ) {
    return attach( job, pusher, null );
  }

  /** @param streamKey the run's {@link EndedRuns#key} when Tray keeps its log and wants its lines, else null */
  public static Detach attach( Job job, RunEventPusher pusher, String streamKey ) {
    RunLogStream stream = stream( streamKey, pusher );
    LogRelay relay = LogRelay.start( job.getLogChannelId(), pusher, stream );
    job.addJobListener( new JobListener() {
      @Override
      public void jobStarted( Job j ) {
        pusher.enqueue( "status", run(), Map.of( "state", "running" ) );
      }

      @Override
      public void jobFinished( Job j ) {
        String state = j.isStopped() ? "stopped" : j.getErrors() > 0 ? "failed" : "finished";
        pusher.enqueue( "status", run(), Map.of( "state", state, "errors", j.getErrors() ) );
        end( relay, stream, pusher, state );
      }
    } );
    job.addJobEntryListener( new JobEntryListener() {
      @Override
      public void beforeExecution( Job j, JobEntryCopy copy, JobEntryInterface entry ) {
        // only failures are sent
      }

      @Override
      public void afterExecution( Job j, JobEntryCopy copy, JobEntryInterface entry, Result result ) {
        if ( result != null && !result.getResult() ) {
          Map<String, Object> data = new LinkedHashMap<>();
          data.put( "errors", result.getNrErrors() );
          data.put( "message", copy.getName() + " failed" );
          pusher.enqueue( "error", entry( copy.getName(), copy.getNr() ), data );
        }
      }
    } );
    return () -> {
      relay.stop();
      pusher.close();
    };
  }

  private static RunLogStream stream( String streamKey, RunEventPusher pusher ) {
    return streamKey != null && RunLogStream.supported()
      ? new RunLogStream( streamKey, pusher, KettleLogStore.getAppender() ) : null;
  }

  /** The run ended: without a stream the relay stops and the end goes now; with one, once the log file is written. */
  private static void end( LogRelay relay, RunLogStream stream, RunEventPusher pusher, String state ) {
    if ( stream == null ) {
      relay.stop();
      pusher.finish( state );
    } else {
      stream.ended( state );
    }
  }

  private static void attachStep( StepMetaDataCombi combi, RunEventPusher pusher ) {
    StepInterface step = combi.step;
    if ( step == null ) {
      return;
    }
    String name = combi.stepMeta != null ? combi.stepMeta.getName() : step.getStepname();
    int copy = step.getCopy();
    step.addStepListener( new StepListener() {
      @Override
      public void stepActive( Trans t, StepMeta meta, StepInterface s ) {
        pusher.enqueue( "metrics", step( name, copy ), metrics( s ) );
      }

      @Override
      public void stepFinished( Trans t, StepMeta meta, StepInterface s ) {
        pusher.enqueue( "metrics", step( name, copy ), metrics( s ) );
        if ( s.getErrors() > 0 ) {
          Map<String, Object> data = new LinkedHashMap<>();
          data.put( "errors", s.getErrors() );
          data.put( "message", name + " finished with " + s.getErrors() + ( s.getErrors() == 1 ? " error" : " errors" ) );
          pusher.enqueue( "error", step( name, copy ), data );
        }
      }
    } );
  }

  /**
   * Sends the run's log lines. Kettle calls it for every log line on this Carte, on the thread that logged it, so it
   * only checks the line's channel and queues it; it never throws and never logs.
   */
  static final class LogRelay implements KettleLoggingEventListener {
    private final String root;
    private final RunEventPusher pusher;
    private final RunLogStream stream;
    private volatile boolean stopped;

    private LogRelay( String root, RunEventPusher pusher, RunLogStream stream ) {
      this.root = root;
      this.pusher = pusher;
      this.stream = stream;
    }

    static LogRelay start( String rootChannelId, RunEventPusher pusher ) {
      return start( rootChannelId, pusher, null );
    }

    /** @param stream where the run's lines go for its kept log (CWDI-651), or null */
    static LogRelay start( String rootChannelId, RunEventPusher pusher, RunLogStream stream ) {
      LogRelay relay = new LogRelay( rootChannelId, pusher, stream );
      KettleLogStore.getAppender().addLoggingEventListener( relay );
      if ( stream != null ) {
        stream.relay( relay );
        stream.backfill( rootChannelId );
      }
      return relay;
    }

    void stop() {
      stopped = true;
      KettleLogStore.getAppender().removeLoggingEventListener( this );
    }

    @Override
    public void eventAdded( KettleLoggingEvent event ) {
      try {
        if ( stopped || !( event.getMessage() instanceof LogMessage ) ) {
          return;
        }
        LogMessage m = (LogMessage) event.getMessage();
        LogLevel level = m.getLevel() == null ? LogLevel.BASIC : m.getLevel();
        if ( level == LogLevel.ROWLEVEL && stream == null || !belongsToRun( m.getLogChannelId() ) ) {
          return;
        }
        if ( stream != null ) {
          stream.heard( event ); // the kept log has every line, as the run's log file
          if ( level == LogLevel.ROWLEVEL ) {
            return;
          }
        }
        String text = m.getMessage();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put( "level", level.getDescription() );
        if ( m.getSubject() != null ) {
          data.put( "subject", m.getSubject() );
        }
        data.put( "message", text == null ? "" : text.length() <= MAX_MESSAGE ? text : text.substring( 0, MAX_MESSAGE ) + "…" );
        if ( m.isError() ) {
          data.put( "error", true );
        }
        pusher.enqueue( "log", run(), data );
      } catch ( RuntimeException e ) {
        // a log line we can't read is not sent; logging must never fail because of us
      }
    }

    /** Whether the channel is the run's own or below it in Kettle's logging tree. */
    boolean belongsToRun( String channelId ) {
      String id = channelId;
      LoggingRegistry registry = LoggingRegistry.getInstance();
      for ( int i = 0; id != null && i < MAX_DEPTH; i++ ) {
        if ( id.equals( root ) ) {
          return true;
        }
        LoggingObjectInterface o = registry.getLoggingObject( id );
        LoggingObjectInterface parent = o == null ? null : o.getParent();
        id = parent == null ? null : parent.getLogChannelId();
      }
      return false;
    }
  }

  // ------------------------------------------------------------------ event parts

  static Map<String, Object> run() {
    return Map.of( "type", "run" );
  }

  static Map<String, Object> step( String name, int copy ) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "type", "step" );
    m.put( "name", name );
    m.put( "copy", copy );
    return m;
  }

  static Map<String, Object> entry( String name, int nr ) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "type", "entry" );
    m.put( "name", name );
    m.put( "copy", nr );
    return m;
  }

  static Map<String, Object> metrics( StepInterface s ) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "linesRead", s.getLinesRead() );
    m.put( "linesWritten", s.getLinesWritten() );
    m.put( "linesInput", s.getLinesInput() );
    m.put( "linesOutput", s.getLinesOutput() );
    m.put( "linesUpdated", s.getLinesUpdated() );
    m.put( "linesRejected", s.getLinesRejected() );
    m.put( "errors", s.getErrors() );
    return m;
  }
}
