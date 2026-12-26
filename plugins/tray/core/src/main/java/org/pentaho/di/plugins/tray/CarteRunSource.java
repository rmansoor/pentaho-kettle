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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/** The transformations and jobs this Carte holds, read the same way GetStatusServlet does. */
public class CarteRunSource implements WorkerSnapshot.RunSource {

  /** Carte variable Tray sets on runs it dispatches, so the run can be matched to Tray's job. */
  public static final String TRAY_JOB_ID_VARIABLE = "TRAY_JOB_ID";

  private final TransformationMap transformations;
  private final JobMap jobs;

  /**
   * Runs a restart couldn't stop (CWDI-459). They belong to the process before the restart: Tray ended them as lost
   * when the worker registered again, so reporting them now would bring them back.
   */
  private static final java.util.Set<String> HIDDEN = java.util.concurrent.ConcurrentHashMap.newKeySet();

  static void hide( java.util.Collection<String> carteIds ) {
    HIDDEN.addAll( carteIds );
  }

  static boolean isHidden( String carteId ) {
    return HIDDEN.contains( carteId );
  }

  static void unhideAll() {
    HIDDEN.clear();
  }

  public CarteRunSource( TransformationMap transformations, JobMap jobs ) {
    this.transformations = transformations;
    this.jobs = jobs;
  }

  @Override
  public List<WorkerSnapshot.Run> currentRuns() {
    List<WorkerSnapshot.Run> runs = new ArrayList<>();
    for ( CarteObjectEntry entry : transformations.getTransformationObjects() ) {
      if ( HIDDEN.contains( entry.getId() ) ) {
        continue;
      }
      Trans trans = transformations.getTransformation( entry );
      if ( trans != null ) {
        int errors = trans.getErrors();
        String guarded = MemoryGuard.stoppedWhy( trans );
        String status = guarded( status( trans.getStatus(), trans.isStopped(), errors ), guarded );
        Instant began = instant( trans.getCurrentDate() );
        boolean ended = trans.isFinishedOrStopped() && !trans.isRunning();
        // CWDI-437: the failing step and its first error line, not only how many errors
        WorkerSnapshot.Run run = new WorkerSnapshot.Run( entry.getId(), "trans",
          name( entry.getName(), trans.getFilename(), entry.getId() ), status,
          guarded != null ? guarded : RunErrors.of( trans, ended ), began,
          ended ? end( trans, began, trans.getLogDate() ) : null,
          trans.getVariable( TRAY_JOB_ID_VARIABLE ), RunEnds.isStarting( entry.getId(), status ) );
        if ( run.endedAt != null ) {
          run.usage = RunUsage.of( trans, began );
        }
        run.errorCode = guarded == null ? null : MemoryGuard.stoppedCode( trans );
        runs.add( run );
      }
    }
    for ( CarteObjectEntry entry : jobs.getJobObjects() ) {
      if ( HIDDEN.contains( entry.getId() ) ) {
        continue;
      }
      Job job = jobs.getJob( entry );
      if ( job != null ) {
        int errors = job.getErrors();
        String guarded = MemoryGuard.stoppedWhy( job );
        String status = guarded( status( job.getStatus(), job.isStopped(), errors ), guarded );
        Instant began = instant( job.getCurrentDate() );
        boolean ended = ( job.isFinished() || job.isStopped() ) && !job.isActive();
        WorkerSnapshot.Run run = new WorkerSnapshot.Run( entry.getId(), "job",
          name( entry.getName(), job.getFilename(), entry.getId() ), status,
          guarded != null ? guarded : RunErrors.of( job, ended ), began,
          ended ? end( job, began, job.getLogDate() ) : null,
          job.getVariable( TRAY_JOB_ID_VARIABLE ), RunEnds.isStarting( entry.getId(), status ) );
        if ( run.endedAt != null ) {
          run.usage = RunUsage.of( job, began );
        }
        run.errorCode = guarded == null ? null : MemoryGuard.stoppedCode( job );
        runs.add( run );
      }
    }
    // Read with every heartbeat, so what is kept of a run's sub-runs goes soon after Carte drops the run.
    TrayJobStartExtensionPoint.SUB_RUNS.retain( runs.stream().map( r -> r.carteId ).collect( Collectors.toSet() ) );
    return runs;
  }

  /**
   * A run's name, never blank (CWDI-458): its own, else its file's name, else its Carte id. An unsaved pipeline has no
   * name, and Tray refuses a run without one.
   */
  static String name( String name, String filename, String carteId ) {
    if ( name != null && !name.isBlank() ) {
      return name;
    }
    if ( filename != null && !filename.isBlank() ) {
      String f = filename.replace( '\\', '/' );
      String base = f.substring( f.lastIndexOf( '/' ) + 1 ).trim();
      if ( !base.isEmpty() ) {
        return base;
      }
    }
    return carteId;
  }

  /**
   * A run the memory guard stopped failed (CWDI-444): once it has ended it says "Finished (with errors)", not
   * "Stopped", so Tray records a failure with the guard's reason rather than a stop someone asked for.
   */
  static String guarded( String status, String guardSaid ) {
    if ( guardSaid == null || status == null ) {
      return status;
    }
    return Trans.STRING_STOPPED.equals( status ) || Trans.STRING_FINISHED.equals( status )
      ? Trans.STRING_FINISHED_WITH_ERRORS : status;
  }

  /** Kettle calls a run that was stopped "Finished" once its last step or entry has ended. */
  private static String status( String kettles, boolean stopped, int errors ) {
    return stopped && errors == 0 && Trans.STRING_FINISHED.equals( kettles ) ? Trans.STRING_STOPPED : kettles;
  }

  /**
   * When the run ended (CWDI-341): noted when Kettle said so. Kettle's own log date is only that end when a log table is
   * written, so it is used only for a run that ended before this plugin was there to note it.
   */
  private static Instant end( Object run, Instant began, Date logDate ) {
    Instant noted = RunEnds.endOf( run, began );
    return noted != null ? noted : instant( logDate );
  }

  /**
   * Kettle's getStartDate/getEndDate are the log table's date range (getStartDate is Const.MIN_DATE, 1900, without a
   * log table), not when the run ran. getCurrentDate is set when execution begins and getLogDate again when it ends.
   */
  private static Instant instant( Date d ) {
    return d == null ? null : d.toInstant();
  }
}
