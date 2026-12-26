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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/**
 * Restarts this worker in place, for an admin on the Tray page (CWDI-459), so nobody has to log in to its machine.
 * It takes no new runs, stops its runs, clears what they left (Carte's ended runs, the memory guard's reservations,
 * a garbage collection), then registers again as a new process, with the same id, secret and keys. Tray ends the runs
 * of the old process as lost then, and a job tries again if its {@code maxAttempts} allows.
 *
 * <p>It is not a new JVM: a run that ignores the stop keeps going. Such runs are named in the registration ("N runs
 * didn't stop; restart the worker's process"), for the page to show, and are no longer reported.
 */
final class WorkerRestart {

  /** How long the runs have to stop. */
  static final long WAIT_MS = 60_000;
  private static final long POLL_MS = 250;

  /** What the restart acts on. Separate so it can be tested without Carte. */
  interface Engine {
    /** Carte ids of the runs that are going. */
    List<String> activeRuns();

    /** Stops the heartbeat, without deregistering: the stopped runs are not reported as stopped by someone. */
    void pauseRegistration();

    void stopAll();

    /** Takes the runs that have ended out of Carte. */
    void dropEnded();

    /** Forgets the memory guard's state for the old runs, and collects garbage. */
    void resetGuard();

    void reRegister( Instant startedAt, Map<String, Object> note );
  }

  /** One restart at a time, whoever asks. */
  private static final AtomicBoolean RESTARTING = new AtomicBoolean();

  private final Engine engine;
  private final LogChannelInterface log;
  private final long waitMs;
  private final long pollMs;
  private final Supplier<Instant> clock;

  WorkerRestart( Engine engine, LogChannelInterface log ) {
    this( engine, log, WAIT_MS, POLL_MS, Instant::now );
  }

  WorkerRestart( Engine engine, LogChannelInterface log, long waitMs, long pollMs, Supplier<Instant> clock ) {
    this.engine = engine;
    this.log = log;
    this.waitMs = waitMs;
    this.pollMs = pollMs;
    this.clock = clock;
  }

  boolean isRestarting() {
    return RESTARTING.get();
  }

  /**
   * Starts a restart on {@code executor}; the runs it stops, or null when a restart is already under way.
   */
  Integer start( String requestedBy, Executor executor ) {
    if ( !RESTARTING.compareAndSet( false, true ) ) {
      return null;
    }
    int going;
    try {
      going = engine.activeRuns().size();
      log.logBasic( "Restarting this worker for Tray, asked by " + requestedBy + ": stopping " + going + " run(s)" );
      executor.execute( () -> run( requestedBy ) );
    } catch ( RuntimeException e ) {
      RESTARTING.set( false );
      throw e;
    }
    return going;
  }

  private void run( String requestedBy ) {
    Map<String, Object> note = new LinkedHashMap<>();
    note.put( "requestedBy", requestedBy );
    List<String> left = List.of();
    RunGate.pause();
    try {
      engine.pauseRegistration();
      engine.stopAll();
      long start = System.nanoTime();
      left = engine.activeRuns();
      while ( !left.isEmpty() && ( System.nanoTime() - start ) / 1_000_000 < waitMs ) {
        Thread.sleep( pollMs );
        left = engine.activeRuns();
      }
      if ( !left.isEmpty() ) {
        CarteRunSource.hide( left );
        log.logError( left.size() + " run(s) didn't stop within " + waitMs / 1000 + " s: " + left
          + ". They keep going; restart the worker's process to end them" );
        note.put( "message", left.size() + ( left.size() == 1 ? " run didn't" : " runs didn't" )
          + " stop; restart the worker's process" );
      }
      engine.dropEnded();
      engine.resetGuard();
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      note.put( "message", "the restart was interrupted" );
    } catch ( RuntimeException e ) {
      log.logError( "The restart failed half way; registering again anyway: " + e, e );
      note.put( "message", "the restart failed half way: " + e );
    } finally {
      Instant at = clock.get();
      note.put( "at", at.toString() );
      note.put( "runsNotStopped", left.size() );
      try {
        engine.reRegister( at, note );
        log.logBasic( "Restarted: registering with Tray again as a process started at " + at );
      } catch ( RuntimeException e ) {
        log.logError( "Couldn't register with Tray again after the restart: " + e, e );
      } finally {
        RunGate.resume();
        RESTARTING.set( false );
      }
    }
  }

  /** The restart of this Carte. */
  static Engine carte( LogChannelInterface log, TransformationMap transformations, JobMap jobs ) {
    return new Engine() {
      @Override public List<String> activeRuns() {
        List<String> ids = new ArrayList<>();
        for ( WorkerSnapshot.Run r : new CarteRunSource( transformations, jobs ).currentRuns() ) {
          if ( r.isActive() ) {
            ids.add( r.carteId );
          }
        }
        return ids;
      }

      @Override public void pauseRegistration() {
        TrayCarte.pauseRegistration();
      }

      @Override public void stopAll() {
        for ( CarteObjectEntry e : transformations.getTransformationObjects() ) {
          Trans t = transformations.getTransformation( e );
          if ( t != null && ( t.isRunning() || t.isPaused() || t.isPreparing() || t.isInitializing() ) ) {
            t.stopAll();
          }
        }
        for ( CarteObjectEntry e : jobs.getJobObjects() ) {
          Job j = jobs.getJob( e );
          if ( j != null && j.isActive() ) {
            j.stopAll();
          }
        }
      }

      @Override public void dropEnded() {
        for ( CarteObjectEntry e : new ArrayList<>( transformations.getTransformationObjects() ) ) {
          Trans t = transformations.getTransformation( e );
          if ( t == null || t.isFinishedOrStopped() && !t.isRunning() ) {
            transformations.removeTransformation( e );
          }
        }
        for ( CarteObjectEntry e : new ArrayList<>( jobs.getJobObjects() ) ) {
          Job j = jobs.getJob( e );
          if ( j == null || !j.isActive() ) {
            jobs.removeJob( e );
          }
        }
      }

      @Override public void resetGuard() {
        MemoryGuard.resetAfterRestart();
        System.gc(); // NOSONAR: the point of the restart is to give back what the old runs held
      }

      @Override public void reRegister( Instant startedAt, Map<String, Object> note ) {
        TrayCarte.registerAgain( log, startedAt, note );
      }
    };
  }
}
