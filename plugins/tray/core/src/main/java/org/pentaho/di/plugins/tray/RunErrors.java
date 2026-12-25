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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Pattern;

import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobEntryResult;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMetaDataCombi;

/**
 * Why a run on this worker failed, in one short line for Tray (CWDI-437): the step or job entry that failed and the first
 * error line it logged, instead of only how many errors there were. Lines that carry a row's values (Kettle writes a row
 * as {@code [a], [b]}), stack frames and bare headers such as "Unexpected error" are skipped; when no line is left, the
 * step is named alone. Parameter values and rows stay in the run's log, which only administrators read.
 */
final class RunErrors {

  /** Most characters of a logged line that are kept. */
  static final int MAX_LINE = 200;
  /** Kettle's text of a row: one or more values in brackets, separated by ", " (RowMeta.getString). */
  private static final Pattern ROW = Pattern.compile( "\\[[^\\]]*\\](, \\[[^\\]]*\\])+|:\\s*\\[[^\\]]*\\]\\s*$" );
  /** Lines that say only that something went wrong, or where. */
  private static final Pattern NOTHING_SAID = Pattern.compile(
    "(?i)^(unexpected error|error|errors detected!?|an error occurred, processing will be stopped|error initializing step.*|"
      + "error while (processing|running).*)\\s*:?$|^at\\s+[\\w.$]+\\(.*\\)$|^\\s*(\\.\\.\\.|caused by:?)\\s*$|.*:$" );
  /** What is said of a run once it ended: read once, not at every heartbeat. */
  private static final Map<Object, String> ENDED = Collections.synchronizedMap( new WeakHashMap<>() );

  private RunErrors() {
  }

  /** A failed transformation's error; null when it has none. */
  static String of( Trans trans, boolean ended ) {
    int errors = trans.getErrors();
    if ( errors <= 0 ) {
      return null;
    }
    return remembered( trans, ended, () -> {
      List<StepMetaDataCombi> steps = trans.getSteps();
      for ( StepMetaDataCombi c : steps == null ? List.<StepMetaDataCombi>of() : steps ) {
        StepInterface s = c.step;
        if ( s != null && s.getErrors() > 0 ) {
          String channel = s.getLogChannel() == null ? null : s.getLogChannel().getLogChannelId();
          return text( "step", s.getStepname(), firstLine( messages( channel ) ), errors );
        }
      }
      return count( errors );
    } );
  }

  /** A failed job's error; null when it has none. */
  static String of( Job job, boolean ended ) {
    int errors = job.getErrors();
    if ( errors <= 0 ) {
      return null;
    }
    return remembered( job, ended, () -> {
      List<JobEntryResult> results = job.getJobEntryResults();
      for ( JobEntryResult r : results == null ? List.<JobEntryResult>of() : results ) {
        if ( r.getResult() != null && ( !r.getResult().getResult() || r.getResult().getNrErrors() > 0 ) ) {
          return text( "job entry", r.getJobEntryName(), firstLine( messages( r.getLogChannelId() ) ), errors );
        }
      }
      return count( errors );
    } );
  }

  private static String remembered( Object run, boolean ended, java.util.function.Supplier<String> work ) {
    String known = ended ? ENDED.get( run ) : null;
    if ( known != null ) {
      return known;
    }
    String said;
    try {
      said = work.get();
    } catch ( RuntimeException | LinkageError e ) {
      said = null;
    }
    if ( said == null ) {
      return null;
    }
    if ( ended ) {
      ENDED.put( run, said );
    }
    return said;
  }

  /** "N error(s)", as before: when the failing step can't be found. */
  static String count( int errors ) {
    return errors + ( errors == 1 ? " error" : " errors" );
  }

  /** The step's name and its line, or the name alone; the count when there is no name. */
  static String text( String kind, String name, String line, int errors ) {
    if ( name == null || name.isBlank() ) {
      return count( errors );
    }
    String who = "the " + kind + " \"" + cut( name.strip(), 100 ) + "\"";
    return line == null ? who + " failed; the worker's log says why" : who + " failed: " + line;
  }

  /** The error messages logged on a channel and on the channels below it (a job entry's transformation), oldest first. */
  static List<String> messages( String channel ) {
    if ( channel == null || channel.isEmpty() || KettleLogStore.getAppender() == null ) {
      return List.of();
    }
    List<String> channels = new ArrayList<>();
    channels.add( channel );
    List<String> below = LoggingRegistry.getInstance().getLogChannelChildren( channel );
    if ( below != null ) {
      channels.addAll( below );
    }
    List<String> out = new ArrayList<>();
    for ( KettleLoggingEvent e : KettleLogStore.getAppender().getLogBufferFromTo( channels, false, 0,
      KettleLogStore.getAppender().getLastBufferLineNr() ) ) {
      if ( e.getLevel() == LogLevel.ERROR && e.getMessage() instanceof LogMessage ) {
        String m = ( (LogMessage) e.getMessage() ).getMessage();
        if ( m != null ) {
          out.add( m );
        }
      }
    }
    return out;
  }

  /** The first line of these messages that says something and holds no row; null when there is none. */
  static String firstLine( List<String> messages ) {
    for ( String m : messages ) {
      for ( String line : m.split( "\\R" ) ) {
        String l = line.strip();
        if ( l.isEmpty() || ROW.matcher( l ).find() || l.toLowerCase().contains( "causing abort" ) || NOTHING_SAID.matcher( l ).matches() ) {
          continue;
        }
        return cut( l, MAX_LINE );
      }
    }
    return null;
  }

  private static String cut( String s, int most ) {
    return s.length() <= most ? s : s.substring( 0, most - 1 ).strip() + "…";
  }
}
