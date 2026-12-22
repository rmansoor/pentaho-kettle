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

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * Lets this Carte finish its running work before it stops (CWDI-181), up to {@code shutdown_wait_seconds}:
 * <ol>
 *   <li>takes no new runs from Tray, and drains itself in Tray so none are sent;</li>
 *   <li>waits until nothing runs any more, whoever started it. Heartbeats go on meanwhile;</li>
 *   <li>tells Tray how the last runs ended, or Tray would count them as lost;</li>
 *   <li>deregisters.</li>
 * </ol>
 * It must run <b>before</b> Java starts to shut down. A shutdown hook is too late: Java runs all hooks at once, and one
 * of Kettle's closes its file layer, so running work fails at the next file it opens. See {@link SigtermHandler}.
 * <p>
 * The limit always wins. Nothing here waits for Tray without a limit of its own, so a Tray that doesn't answer can't
 * hold up the runs or the stop. Deregistering has its own few seconds on top.
 */
final class GracefulStop {

  /** How long to keep telling Tray how the last runs ended, once nothing runs any more. */
  static final long REPORT_MS = 30_000;
  /** Nothing may run for this long before the work counts as done: a run's last steps come after it shows as ended. */
  private static final long SETTLE_MS = 1_000;
  private static final long POLL_MS = 250;
  private static final long RETRY_MS = 2_000;

  private final TrayRegistrationService service;
  private final LogChannelInterface log;
  private final long waitMs;
  private final long reportMs;

  GracefulStop( TrayRegistrationService service, LogChannelInterface log, long waitMs, long reportMs ) {
    this.service = service;
    this.log = log;
    this.waitMs = waitMs;
    this.reportMs = reportMs;
  }

  /** Returns when Carte may stop. Never throws. */
  void run() {
    try {
      finishRuns();
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    } catch ( RuntimeException e ) {
      log.logError( "Stopping without waiting for the running work: " + e, e );
    } finally {
      service.stop(); // deregisters; the shutdown hook finds it done
    }
  }

  private void finishRuns() throws InterruptedException {
    long start = System.nanoTime();
    RunGate.close();
    log.logBasic( "Stopping: this Carte takes no new jobs from Tray and waits up to " + waitMs / 1000
      + " s for its running work" + describe( service.activeRuns() ) );

    Future<TrayRegistrationService.Drained> drain = service.drain();
    long nextTry = 0;
    boolean drained = false;
    long idleSince = -1;
    Future<Boolean> report = null;
    while ( true ) {
      long now = elapsed( start );
      if ( !drained && drain.isDone() ) {
        TrayRegistrationService.Drained answer = get( drain, TrayRegistrationService.Drained.NOT_YET );
        if ( answer == TrayRegistrationService.Drained.OLD_TRAY ) {
          log.logBasic( "This Tray is too old to let a worker finish its work first (it needs CWDI-181), so this Carte "
            + "stops at once, as before" );
          return;
        }
        drained = answer == TrayRegistrationService.Drained.YES;
        if ( !drained && now >= nextTry ) {
          drain = service.drain();
          nextTry = now + RETRY_MS;
        }
      }
      List<WorkerSnapshot.Run> active = service.activeRuns();
      boolean busy = !active.isEmpty() || RunGate.starting() > 0;
      if ( now >= waitMs ) {
        if ( busy ) {
          log.logError( "Stopping now: the " + waitMs / 1000 + " s for running work are over. Cut off"
            + describe( active ) + ". Tray counts the jobs it sent here as lost, or queues them again if they have "
            + "attempts left" );
        } else {
          log.logBasic( "Stopping now: Tray may not know how the last runs ended" );
        }
        return;
      }
      if ( busy ) {
        idleSince = -1;
        report = null;
      } else {
        if ( idleSince < 0 ) {
          idleSince = now;
          log.logBasic( "The running work is done after " + now / 1000 + " s" );
        }
        if ( now - idleSince < Math.min( SETTLE_MS, reportMs ) ) {
          // not yet
        } else if ( report == null ) {
          report = service.reportRuns();
        } else if ( report.isDone() ) {
          if ( get( report, false ) ) {
            return;
          }
          if ( now - idleSince >= reportMs ) {
            log.logError( "Stopping although Tray didn't confirm how the last runs ended: it isn't answering. It may "
              + "count them as lost" );
            return;
          }
          Thread.sleep( Math.min( RETRY_MS, Math.max( 1, waitMs - now ) ) );
          report = service.reportRuns();
        } else if ( now - idleSince >= reportMs ) {
          log.logError( "Stopping although Tray didn't confirm how the last runs ended: it isn't answering. It may "
            + "count them as lost" );
          return;
        }
      }
      Thread.sleep( Math.min( POLL_MS, Math.max( 1, waitMs - now ) ) );
    }
  }

  private static long elapsed( long start ) {
    return TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - start );
  }

  private static <T> T get( Future<T> done, T otherwise ) throws InterruptedException {
    try {
      return done.get( 0, TimeUnit.MILLISECONDS );
    } catch ( ExecutionException | TimeoutException | java.util.concurrent.CancellationException e ) {
      return otherwise;
    }
  }

  private static String describe( List<WorkerSnapshot.Run> runs ) {
    if ( runs.isEmpty() ) {
      return ": none";
    }
    return ": " + runs.stream().limit( 20 ).map( r -> r.kind + " '" + r.name + "' (" + r.carteId + ")" )
      .collect( Collectors.joining( ", " ) ) + ( runs.size() > 20 ? " and " + ( runs.size() - 20 ) + " more" : "" );
  }
}
