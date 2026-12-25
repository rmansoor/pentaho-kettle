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

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/**
 * The per-run memory guard (CWDI-444): one run can't take its neighbours down by filling the worker's heap.
 * <p>
 * All runs share one heap, and the JVM can't say what live memory each run holds. So the guard looks at two figures:
 * the worker's heap after garbage collection (exact, for the whole worker), and each run's estimate
 * ({@link MemoryEstimate}: its row buffers and the steps known to keep rows). Every {@link #PERIOD_MS}:
 * <ul>
 *   <li>a run whose estimate is over its own limit ({@code TRAY_MEMORY_LIMIT_MB}, from Tray) is stopped;</li>
 *   <li>when the heap after a collection is at or above {@code TRAY_MEMORY_GUARD_PERCENT} of its maximum (85 by default,
 *       0 turns the guard off), the run most over its limit is stopped, or else the run with the largest estimate, or on
 *       a tie the one that started last, to protect the worker. Its message says so: it may not be over any limit.</li>
 * </ul>
 * Every run over its own limit is stopped in the same check (CWDI-449). Stops that protect the worker come at most one
 * every {@link #PAUSE_MS}, so garbage collection can show what the last one freed. A stopped run reports
 * failed, with error code {@link #ERROR_CODE} and a message naming the figure and the limit; Tray doesn't queue it again.
 * Each stop is logged at the warning level, with the figures, so an administrator can tune the settings.
 */
final class MemoryGuard {

  static final String ERROR_CODE = "memory_guard";
  static final String PERCENT_SETTING = "TRAY_MEMORY_GUARD_PERCENT";
  static final String LIMIT_VARIABLE = "TRAY_MEMORY_LIMIT_MB";
  static final int DEFAULT_PERCENT = 85;
  static final long PERIOD_MS = 2_000;
  static final long PAUSE_MS = 10_000;

  /** A run the guard may stop. */
  record Candidate( Object run, String trayJobId, Instant began, long estimateBytes, long limitBytes ) {
    long overBy() {
      return limitBytes > 0 ? estimateBytes - limitBytes : Long.MIN_VALUE;
    }
  }

  /** The run to stop, and what its message says. */
  record Decision( Candidate run, String message ) {
  }

  /** Runs the guard stopped → what they say. */
  private static final Map<Object, String> STOPPED = Collections.synchronizedMap( new WeakHashMap<>() );

  private static ScheduledExecutorService loop;

  /** How long Tray leaves a worker alone after it refused a run for high memory (CWDI-445). */
  static final int RETRY_AFTER_SECONDS = 15;

  /** Why the worker takes no new runs now, or null (CWDI-445). Replaced in tests. */
  static volatile java.util.function.Supplier<String> high = MemoryGuard::refusal;

  /** The guard's percentage while it is on, else 0, and the maps it watches (CWDI-445). */
  private static volatile int activePercent;
  private static volatile TransformationMap watchedTransformations;
  private static volatile JobMap watchedJobs;

  /** Why this worker takes no new runs now, or null: see {@link #refusal(int, int, int)}. */
  static String refusal() {
    int guard = activePercent;
    TransformationMap t = watchedTransformations;
    JobMap j = watchedJobs;
    if ( guard <= 0 || t == null || j == null ) {
      return null;
    }
    try {
      int going = candidates( t, j ).size();
      return going == 0 ? null : refusal( heapPercent(), guard, going );
    } catch ( RuntimeException | LinkageError e ) {
      return null; // never refuse because the guard itself failed
    }
  }

  /**
   * New runs are refused while the heap is at the guard after garbage collection and Tray's runs are going. With none
   * going the worker always takes runs: the figure may be from before its last runs ended, and with nothing allocating
   * no collection comes to update it, so refusing then could last for ever.
   */
  static String refusal( int heapPercent, int guardPercent, int runsGoing ) {
    if ( guardPercent <= 0 || heapPercent < 0 || heapPercent < guardPercent || runsGoing <= 0 ) {
      return null;
    }
    return "this worker's memory is " + heapPercent + "% full after garbage collection (its guard is at "
      + guardPercent + "%); it takes no new runs until it is below";
  }
  private static long lastStop;

  static void resetPause() {
    lastStop = 0;
  }

  /**
   * The runs to stop in one check (CWDI-449). Every run over its own limit, most over first: each is wrong on its own
   * account, and runs that grow together outpace one stop at a time. Only when none is, and the heap is at the guard,
   * the run holding the most, and only if {@code protectAllowed}: the guard waits {@link #PAUSE_MS} between such stops
   * to see what the last one freed.
   */
  static List<Decision> decide( List<Candidate> runs, int heapPercent, int guardPercent, boolean protectAllowed ) {
    if ( guardPercent <= 0 || runs.isEmpty() ) {
      return List.of();
    }
    List<Decision> over = new ArrayList<>();
    runs.stream().filter( c -> c.overBy() > 0 )
      .sorted( Comparator.comparingLong( Candidate::overBy ).thenComparing( Candidate::began,
        Comparator.nullsFirst( Comparator.naturalOrder() ) ).reversed() )
      .forEach( c -> over.add( overLimit( c ) ) );
    if ( !over.isEmpty() ) {
      return over;
    }
    if ( !protectAllowed ) {
      return List.of();
    }
    Decision d = choose( runs, heapPercent, guardPercent );
    return d == null ? List.of() : List.of( d );
  }

  private static Decision overLimit( Candidate c ) {
    return new Decision( c, "The run was stopped: it held about " + size( c.estimateBytes() )
      + ", over its memory limit of " + size( c.limitBytes() ) + "." );
  }

  private MemoryGuard() {
  }

  /**
   * Which run to stop, if any.
   *
   * @param heapPercent  the heap's use after the last collection, as a share of its maximum; negative when unknown
   * @param guardPercent the guard's setting; 0 is off
   */
  static Decision choose( List<Candidate> runs, int heapPercent, int guardPercent ) {
    if ( guardPercent <= 0 || runs.isEmpty() ) {
      return null;
    }
    Candidate over = runs.stream().filter( c -> c.overBy() > 0 )
      .max( Comparator.comparingLong( Candidate::overBy ).thenComparing( Candidate::began, Comparator.nullsFirst( Comparator.naturalOrder() ) ) )
      .orElse( null );
    if ( over != null ) {
      return overLimit( over );
    }
    if ( heapPercent < guardPercent ) {
      return null;
    }
    Candidate most = runs.stream()
      .max( Comparator.comparingLong( Candidate::estimateBytes ).thenComparing( Candidate::began, Comparator.nullsFirst( Comparator.naturalOrder() ) ) )
      .orElseThrow();
    return new Decision( most, "The run was stopped to protect the worker: its memory was " + heapPercent
      + "% full after garbage collection, and this run held about " + size( most.estimateBytes() )
      + ", the most of the runs here. It wasn't over a limit of its own." );
  }

  /** "about 1.3 GB" style: MB below 1 GB. */
  static String size( long bytes ) {
    if ( bytes >= 1L << 30 ) {
      return String.format( Locale.ROOT, "%.1f GB", bytes / (double) ( 1L << 30 ) );
    }
    return Math.max( 1, Math.round( bytes / (double) ( 1L << 20 ) ) ) + " MB";
  }

  /** What the guard said of a run it stopped; null for any other run. */
  static String stoppedWhy( Object run ) {
    return run == null ? null : STOPPED.get( run );
  }

  /** The guard's setting from the environment: a percentage from 1 to 99, 0 for off; the default otherwise. */
  static int percent( String value, LogChannelInterface log ) {
    if ( value == null || value.isBlank() ) {
      return DEFAULT_PERCENT;
    }
    try {
      int p = Integer.parseInt( value.trim() );
      if ( p >= 0 && p < 100 ) {
        return p;
      }
    } catch ( NumberFormatException e ) {
      // said below
    }
    if ( log != null ) {
      log.logError( PERCENT_SETTING + " must be a whole number from 0 (off) to 99; " + DEFAULT_PERCENT + " is used" );
    }
    return DEFAULT_PERCENT;
  }

  /** A run's own limit in bytes, from the variable Tray's limit is set as; 0 for none. */
  static long limitBytes( String value ) {
    if ( value == null || value.isBlank() ) {
      return 0;
    }
    try {
      long mb = Long.parseLong( value.trim() );
      return mb > 0 ? mb << 20 : 0;
    } catch ( NumberFormatException e ) {
      return 0;
    }
  }

  /** The heap's use after the last collection of its old generation, as a share of the maximum heap; -1 if unknown. */
  static int heapPercent() {
    long max = Runtime.getRuntime().maxMemory();
    if ( max <= 0 || max == Long.MAX_VALUE ) {
      return -1;
    }
    long used = -1;
    for ( MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans() ) {
      if ( pool.getType() != MemoryType.HEAP || !pool.isCollectionUsageThresholdSupported() ) {
        continue;
      }
      String name = pool.getName().toLowerCase( Locale.ROOT );
      if ( name.contains( "old" ) || name.contains( "tenured" ) ) {
        MemoryUsage u = pool.getCollectionUsage();
        if ( u != null ) {
          used = Math.max( used, 0 ) + u.getUsed();
        }
      }
    }
    return used < 0 ? -1 : (int) Math.min( 100, used * 100 / max );
  }

  /** Starts the guard on this Carte; does nothing when it is off. */
  static synchronized void start( LogChannelInterface log, String setting, TransformationMap transformations,
                                  JobMap jobs ) {
    stop();
    int guardPercent = percent( setting, log );
    if ( guardPercent == 0 ) {
      log.logBasic( "The memory guard is off (" + PERCENT_SETTING + "=0)" );
      return;
    }
    log.logBasic( "The memory guard stops a run over its own memory limit, or the largest run when the heap is "
      + guardPercent + "% full after garbage collection" );
    loop = Executors.newSingleThreadScheduledExecutor( r -> {
      Thread t = new Thread( r, "tray-memory-guard" );
      t.setDaemon( true );
      return t;
    } );
    loop.scheduleWithFixedDelay( () -> look( log, guardPercent, transformations, jobs ), PERIOD_MS, PERIOD_MS,
      TimeUnit.MILLISECONDS );
    watchedTransformations = transformations;
    watchedJobs = jobs;
    activePercent = guardPercent;
  }

  static synchronized void stop() {
    activePercent = 0;
    watchedTransformations = null;
    watchedJobs = null;
    if ( loop != null ) {
      loop.shutdownNow();
      loop = null;
    }
  }

  static void look( LogChannelInterface log, int guardPercent, TransformationMap transformations, JobMap jobs ) {
    try {
      List<Candidate> runs = candidates( transformations, jobs );
      int heap = heapPercent();
      boolean protectAllowed = System.currentTimeMillis() - lastStop >= PAUSE_MS;
      for ( Decision d : decide( runs, heap, guardPercent, protectAllowed ) ) {
        if ( stop( d, heap, log ) && d.run().overBy() <= 0 ) {
          lastStop = System.currentTimeMillis(); // only a stop that protects the worker starts the pause
        }
      }
    } catch ( RuntimeException | LinkageError e ) {
      // the guard never breaks the worker; it looks again next time
    }
  }

  /** The runs Tray sent that are still going, with their estimates and limits. */
  static List<Candidate> candidates( TransformationMap transformations, JobMap jobs ) {
    List<Candidate> out = new ArrayList<>();
    for ( CarteObjectEntry e : transformations.getTransformationObjects() ) {
      Trans t = transformations.getTransformation( e );
      String jobId = t == null ? null : t.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && t.isRunning() && !t.isStopped() && stoppedWhy( t ) == null ) {
        out.add( new Candidate( t, jobId, instant( t.getCurrentDate() ), MemoryEstimate.of( t ),
          limitBytes( t.getVariable( LIMIT_VARIABLE ) ) ) );
      }
    }
    for ( CarteObjectEntry e : jobs.getJobObjects() ) {
      Job j = jobs.getJob( e );
      String jobId = j == null ? null : j.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && j.isActive() && !j.isStopped() && stoppedWhy( j ) == null ) {
        out.add( new Candidate( j, jobId, instant( j.getCurrentDate() ), MemoryEstimate.of( j ),
          limitBytes( j.getVariable( LIMIT_VARIABLE ) ) ) );
      }
    }
    return out;
  }

  /** Notes why, then stops the run as Kettle stops any run. */
  static boolean stop( Decision d, int heapPercent, LogChannelInterface log ) {
    Object run = d.run().run();
    STOPPED.put( run, d.message() );
    if ( log != null ) {
      // Kettle's log has no warning level; this line starts with WARN so it can be found
      log.logMinimal( "WARN memory guard: stopping Tray job " + d.run().trayJobId() + ": estimate about "
        + size( d.run().estimateBytes() ) + ", limit " + ( d.run().limitBytes() > 0 ? size( d.run().limitBytes() )
        : "none" ) + ", heap after garbage collection " + ( heapPercent < 0 ? "unknown" : heapPercent + "%" ) );
    }
    if ( run instanceof Trans t ) {
      t.stopAll();
    } else if ( run instanceof Job j ) {
      j.stopAll();
    }
    return true;
  }

  private static Instant instant( java.util.Date d ) {
    return d == null ? null : d.toInstant();
  }
}
