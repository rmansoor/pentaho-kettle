/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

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
  /** The code of a run without a limit stopped for holding more than its share while the heap was full (CWDI-450). */
  static final String SHARE_CODE = "memory_share";
  static final String PERCENT_SETTING = "TRAY_MEMORY_GUARD_PERCENT";
  static final String LIMIT_VARIABLE = "TRAY_MEMORY_LIMIT_MB";
  /** What Tray learned the run needs, in MB (CWDI-454): admitted and counted by it, but never stopped for it. */
  static final String NEED_VARIABLE = "TRAY_MEMORY_NEED_MB";
  static final int DEFAULT_PERCENT = 85;
  /**
   * 1 s since CWDI-450: in a soak of fast-growing sorts it kept the heap at 73-85% where 2 s reached 86-94%, for about
   * the same CPU (60-70 ms a minute for the guard's thread).
   */
  static final long PERIOD_MS = 1_000;
  /** How often the guard checks, in ms (CWDI-450); {@link #PERIOD_MS} by default, at least 250. */
  static final String PERIOD_SETTING = "TRAY_MEMORY_GUARD_PERIOD_MS";
  /** The memory limit, in MB, of a run Tray sent without one (CWDI-450); unset, such runs have no limit of their own. */
  static final String DEFAULT_LIMIT_SETTING = "TRAY_MEMORY_DEFAULT_LIMIT_MB";
  /** How long a run admitted but not yet going is counted for (CWDI-450). */
  static final long RESERVATION_MS = 60_000;
  static final long PAUSE_MS = 10_000;

  /** A run the guard may stop. */
  record Candidate( Object run, String trayJobId, Instant began, long estimateBytes, long limitBytes, long logBytes,
                    long needBytes ) {
    /** A run without a learned need (CWDI-454). */
    Candidate( Object run, String trayJobId, Instant began, long estimateBytes, long limitBytes, long logBytes ) {
      this( run, trayJobId, began, estimateBytes, limitBytes, logBytes, 0 );
    }

    /** A run whose logging memory isn't known separately (CWDI-647): all of its estimate is rows. */
    Candidate( Object run, String trayJobId, Instant began, long estimateBytes, long limitBytes ) {
      this( run, trayJobId, began, estimateBytes, limitBytes, 0 );
    }

    /** What the run is counted at in the budget while it goes, before what it holds: its limit, need or share. */
    long counted( long shareBytes ) {
      return limitOr( limitBytes, limitOr( needBytes, shareBytes ) );
    }

    long overBy() {
      return limitBytes > 0 ? estimateBytes - limitBytes : Long.MIN_VALUE;
    }
  }

  /** The run to stop, and what its message says. */
  record Decision( Candidate run, String message, String code ) {
    Decision( Candidate run, String message ) {
      this( run, message, ERROR_CODE );
    }

    /** Whether this stop protects the worker (no limit or share of its own broken); only these wait between them. */
    boolean protects() {
      return run.overBy() <= 0 && !SHARE_CODE.equals( code );
    }
  }

  /** Runs the guard stopped → the code they fail with. */
  private static final Map<Object, String> STOPPED_CODE = Collections.synchronizedMap( new WeakHashMap<>() );

  /** The code of a run the guard stopped ({@link #ERROR_CODE} or {@link #SHARE_CODE}); null for any other run. */
  static String stoppedCode( Object run ) {
    return run == null ? null : STOPPED_CODE.get( run );
  }

  /** Runs the guard stopped → what they say. */
  private static final Map<Object, String> STOPPED = Collections.synchronizedMap( new WeakHashMap<>() );

  private static ScheduledExecutorService loop;

  /** How long Tray leaves a worker alone after it refused a run for high memory (CWDI-445). */
  static final int RETRY_AFTER_SECONDS = 15;

  /** Why the worker doesn't take this run now, or null (CWDI-445, CWDI-450). Replaced in tests. */
  static volatile java.util.function.Function<TrayRunRequest, Refusal> admission = MemoryGuard::admission;

  /** The default limit for runs without one, in bytes; 0 when unset (CWDI-450). */
  private static volatile long defaultLimitBytes;
  /** The worker's slots, to share the budget among runs that have no limit (CWDI-450). */
  private static volatile int slots = 1;
  /** Runs admitted but not yet going: Tray job id to [bytes, admitted at ms] (CWDI-450). */
  private static final Map<String, long[]> RESERVED = new java.util.HashMap<>();

  /** Why this worker doesn't take the run now, or null: its heap (CWDI-445) or its memory budget (CWDI-450). */
  /** Why the worker doesn't take a run now, and when to ask again (CWDI-445, CWDI-450, CWDI-453). */
  record Refusal( String message, int retryAfterSeconds ) {
  }

  /** Why this worker doesn't take the run now, or null: its heap (CWDI-445), its pace (CWDI-453) or its budget (CWDI-450). */
  static Refusal admission( TrayRunRequest run ) {
    String high = refusal();
    if ( high != null ) {
      return new Refusal( high, RETRY_AFTER_SECONDS );
    }
    int guard = activePercent;
    TransformationMap t = watchedTransformations;
    JobMap j = watchedJobs;
    if ( guard <= 0 || t == null || j == null ) {
      return null;
    }
    try {
      long budget = Runtime.getRuntime().maxMemory() / 100 * guard;
      long share = budget / Math.max( 1, slots );
      boolean limitless = sizeUnknown( run, defaultLimitBytes );
      long need = need( run, defaultLimitBytes, share );
      long now = System.currentTimeMillis();
      List<Candidate> going = candidates( t, j );
      java.util.Set<String> ended = ended( t, j );
      long unwound = unwinding( now )[ 0 ];
      synchronized ( MemoryGuard.class ) {
        long wait = limitless ? rampWait( now, rampMs, periodMs ) : 0;
        if ( wait > 0 ) {
          return new Refusal( "this worker starts runs without a memory limit a little apart, so it can see how much "
            + "each needs before taking the next; it takes this run in about " + ( ( wait + 999 ) / 1000 ) + " s",
            (int) Math.max( 1, ( wait + 999 ) / 1000 ) );
        }
        String why = admit( run.trayJobId, need, going, ended, unwound, budget, share, now );
        if ( why != null ) {
          // CWDI-456: budget frees as soon as a run ends, so ask again soon (not the heap refusal's 15 s)
          java.util.concurrent.ThreadLocalRandom r = java.util.concurrent.ThreadLocalRandom.current();
          return new Refusal( why, budgetRetry( periodMs, r.nextDouble(), r.nextDouble() ) );
        }
        if ( limitless ) {
          rampStarted( now );
        }
        return null;
      }
    } catch ( RuntimeException | LinkageError e ) {
      return null; // never refuse because the guard itself failed
    }
  }

  /**
   * When to ask again after a budget refusal, in seconds (CWDI-456): two guard checks, ±20% so several Tray
   * dispatchers don't come back to a full worker in step, rounded up or down at random in proportion (so the jitter
   * survives whole seconds), from 1 to 30. {@code jitter} and {@code rounding} are random numbers in [0, 1).
   */
  static int budgetRetry( long periodMs, double jitter, double rounding ) {
    double seconds = periodMs * 2 / 1000.0 * ( 0.8 + 0.4 * jitter );
    long whole = (long) Math.floor( seconds );
    if ( rounding < seconds - whole ) {
      whole++;
    }
    return (int) Math.max( 1, Math.min( 30, whole ) );
  }

  /** How long runs without a limit are watched before the next may start sooner than a check apart, in ms (CWDI-453). */
  static final String RAMP_SETTING = "TRAY_MEMORY_RAMP_MS";
  static final long RAMP_MS = 3_000;
  private static volatile long rampMs = RAMP_MS;
  private static volatile long periodMs = PERIOD_MS;
  /**
   * What a new run is admitted by: its own limit, else the worker's default limit, else the need Tray learned from its
   * pipeline's earlier runs (CWDI-454), else its share.
   */
  static long need( TrayRunRequest run, long defaultLimitBytes, long shareBytes ) {
    if ( run.memoryLimitMb > 0 ) {
      return (long) run.memoryLimitMb << 20;
    }
    if ( defaultLimitBytes > 0 ) {
      return defaultLimitBytes;
    }
    return run.memoryNeedMb > 0 ? (long) run.memoryNeedMb << 20 : shareBytes;
  }

  /** Whether nothing says how big the run gets: no limit and no learned need (CWDI-453, CWDI-454). */
  static boolean sizeUnknown( TrayRunRequest run, long defaultLimitBytes ) {
    return run.memoryLimitMb <= 0 && defaultLimitBytes <= 0 && run.memoryNeedMb <= 0;
  }

  /** When runs without a limit were taken, within the ramp (CWDI-453). */
  private static final java.util.ArrayDeque<Long> RAMP_STARTS = new java.util.ArrayDeque<>();

  /**
   * How long a run without a limit must wait before this worker takes it, in ms; 0 for now (CWDI-453). While another
   * run without a limit was taken less than {@code rampMs} ago, they are taken at most one per {@code periodMs}: each
   * grows before the guard's next look, and the budget then counts it at what it holds.
   */
  static synchronized long rampWait( long nowMs, long rampMs, long periodMs ) {
    RAMP_STARTS.removeIf( at -> nowMs - at >= rampMs );
    if ( rampMs <= 0 || RAMP_STARTS.isEmpty() ) {
      return 0;
    }
    return Math.max( 0, periodMs - ( nowMs - RAMP_STARTS.peekLast() ) );
  }

  static synchronized void rampStarted( long nowMs ) {
    RAMP_STARTS.addLast( nowMs );
  }

  static synchronized void resetRamp() {
    RAMP_STARTS.clear();
  }

  /** The ramp in ms from its setting: {@link #RAMP_MS} when unset or unreadable, 0 for off. */
  static long ramp( String value ) {
    try {
      return value == null || value.isBlank() ? RAMP_MS : Math.max( 0, Long.parseLong( value.trim() ) );
    } catch ( NumberFormatException e ) {
      return RAMP_MS;
    }
  }


  /**
   * Admits the run if what the runs going count for, with those admitted and not yet going, leaves room for
   * {@code needBytes} in the budget; then it counts as admitted until it is going, or for {@link #RESERVATION_MS}. Each
   * run going counts at its limit, or {@code shareBytes} without one, or at what it holds if that is more. A worker
   * with nothing going or admitted takes any run: it runs alone, held to its limit, rather than waiting for ever.
   */
  static String admit( String trayJobId, long needBytes, List<Candidate> going, long budgetBytes, long shareBytes,
                       long nowMs ) {
    return admit( trayJobId, needBytes, going, 0, budgetBytes, shareBytes, nowMs );
  }

  /** As above, with what the runs the guard stopped still hold while they unwind counted as taken (CWDI-452). */
  static String admit( String trayJobId, long needBytes, List<Candidate> going, long unwindingBytes,
                       long budgetBytes, long shareBytes, long nowMs ) {
    return admit( trayJobId, needBytes, going, java.util.Set.of(), unwindingBytes, budgetBytes, shareBytes, nowMs );
  }

  /**
   * As above, where {@code ended} are the Tray jobs whose runs have finished in Carte (CWDI-529): their reservations go
   * at once. A short run can start and end between two admissions, so it is never seen going; its reservation stayed
   * for {@link #RESERVATION_MS}, and a 1-slot worker refused the next run for up to a minute.
   */
  static synchronized String admit( String trayJobId, long needBytes, List<Candidate> going,
                                    java.util.Set<String> ended, long unwindingBytes, long budgetBytes,
                                    long shareBytes, long nowMs ) {
    java.util.Set<String> ids = new java.util.HashSet<>( ended );
    long used = unwindingBytes;
    for ( Candidate c : going ) {
      ids.add( c.trayJobId() );
      used += Math.max( c.counted( shareBytes ), c.estimateBytes() );
    }
    RESERVED.entrySet().removeIf( e -> ids.contains( e.getKey() ) || nowMs - e.getValue()[ 1 ] >= RESERVATION_MS );
    for ( long[] r : RESERVED.values() ) {
      used += r[ 0 ];
    }
    boolean idle = going.isEmpty() && RESERVED.isEmpty() && unwindingBytes <= 0;
    if ( !idle && used + needBytes > budgetBytes ) {
      return "this worker's runs have " + ( used >> 20 ) + " MB of its " + ( budgetBytes >> 20 )
        + " MB memory budget, and this run needs " + ( needBytes >> 20 ) + " MB; it takes the run once enough of them "
        + "have ended";
    }
    if ( trayJobId != null ) {
      RESERVED.put( trayJobId, new long[] { needBytes, nowMs } );
    }
    return null;
  }

  static synchronized void resetReservations() {
    RESERVED.clear();
  }

  /** The limit, or {@code otherwise} when there is none. */
  static long limitOr( long limitBytes, long otherwise ) {
    return limitBytes > 0 ? limitBytes : otherwise;
  }

  /** The check period in ms from its setting: {@link #PERIOD_MS} when unset or unreadable, at least 250. */
  static long period( String value ) {
    try {
      return value == null || value.isBlank() ? PERIOD_MS : Math.max( 250, Long.parseLong( value.trim() ) );
    } catch ( NumberFormatException e ) {
      return PERIOD_MS;
    }
  }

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
      // CWDI-452: runs the guard stopped hold their memory until they unwind, so they count as going till then
      int going = candidates( t, j ).size() + (int) unwinding( System.currentTimeMillis() )[ 1 ];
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
  /** Checks in a row with the heap over {@link #STUCK_PERCENT} (CWDI-452). */
  private static int overStreak;
  /** Over this heap percentage for {@link #STUCK_CHECKS} checks, an unwind no longer holds back the protect stop. */
  static final int STUCK_PERCENT = 95;
  static final int STUCK_CHECKS = 3;
  /** How long a stopped run that hasn't ended is still taken to be unwinding (CWDI-452). */
  static final long UNWIND_MS = 60_000;

  /** Runs the guard stopped → [what they held when stopped, when] (CWDI-452). */
  private static final Map<Object, long[]> HELD = Collections.synchronizedMap( new WeakHashMap<>() );
  /** Whether a stopped run is still going. Replaced in tests. */
  static volatile java.util.function.Predicate<Object> stillGoing = MemoryGuard::stillGoing;

  /** After a restart (CWDI-459): nothing reserved, unwinding or ramping is left from the runs before it. */
  static void resetAfterRestart() {
    resetReservations();
    resetRamp();
    resetPause();
  }

  static void resetPause() {
    lastStop = 0;
    lastRelease = 0;
    overStreak = 0;
    HELD.clear();
  }

  private static boolean stillGoing( Object run ) {
    if ( run instanceof Trans t ) {
      return t.isRunning() && !t.isFinished();
    }
    return run instanceof Job j && j.isActive();
  }

  /** Records a stopped run as unwinding, holding {@code bytes}, from {@code nowMs}. */
  static void unwinding( Object run, long bytes, long nowMs ) {
    HELD.put( run, new long[] { bytes, nowMs } );
  }

  /**
   * What the runs the guard stopped, and that haven't ended, still hold: [bytes, runs] (CWDI-452). Their memory isn't
   * free until their steps unwind, and the guard no longer counts them as runs. One stopped more than
   * {@link #UNWIND_MS} ago no longer counts, so a stuck unwind can't hold the worker back for ever.
   */
  static long[] unwinding( long nowMs ) {
    long bytes = 0;
    long runs = 0;
    synchronized ( HELD ) {
      for ( Map.Entry<Object, long[]> e : HELD.entrySet() ) {
        if ( nowMs - e.getValue()[ 1 ] < UNWIND_MS && stillGoing.test( e.getKey() ) ) {
          bytes += e.getValue()[ 0 ];
          runs++;
        }
      }
    }
    return new long[] { bytes, runs };
  }

  /**
   * Whether a stop to protect the worker may be made now (CWDI-449, CWDI-452): not within {@link #PAUSE_MS} of the
   * last, and not while stopped runs are still unwinding (stopping more would free nothing sooner), unless the heap
   * has been over {@link #STUCK_PERCENT} for {@link #STUCK_CHECKS} checks in a row.
   */
  static boolean protectAllowed( long nowMs, long lastStopMs, boolean unwinding, int overStreakChecks ) {
    return nowMs - lastStopMs >= PAUSE_MS && ( !unwinding || overStreakChecks >= STUCK_CHECKS );
  }

  /**
   * The runs to stop in one check (CWDI-449). Every run over its own limit, most over first: each is wrong on its own
   * account, and runs that grow together outpace one stop at a time. Only when none is, and the heap is at the guard,
   * the run holding the most, and only if {@code protectAllowed}: the guard waits {@link #PAUSE_MS} between such stops
   * to see what the last one freed.
   */
  static List<Decision> decide( List<Candidate> runs, int heapPercent, int guardPercent, boolean protectAllowed ) {
    return decide( runs, heapPercent, guardPercent, 0, 0, protectAllowed );
  }

  static List<Decision> decide( List<Candidate> runs, int heapPercent, int guardPercent, long shareBytes,
                                boolean protectAllowed ) {
    return decide( runs, heapPercent, guardPercent, shareBytes, 0, protectAllowed );
  }

  /**
   * What to stop now (CWDI-449, CWDI-450): every run over its own limit, most over first; and, while the heap is at the
   * guard, every run without a limit holding more than {@code shareBytes} (0: none), most over first, but never the
   * last run still going. Only when there are neither does the largest run get stopped to protect the worker, and that
   * only when {@code protectAllowed}.
   */
  static List<Decision> decide( List<Candidate> runs, int heapPercent, int guardPercent, long shareBytes,
                                long floorBytes, boolean protectAllowed ) {
    if ( guardPercent <= 0 || runs.isEmpty() ) {
      return List.of();
    }
    List<Decision> over = new ArrayList<>();
    runs.stream().filter( c -> c.overBy() > 0 )
      .sorted( Comparator.comparingLong( Candidate::overBy ).thenComparing( Candidate::began,
        Comparator.nullsFirst( Comparator.naturalOrder() ) ).reversed() )
      .forEach( c -> over.add( overLimit( c ) ) );
    if ( shareBytes > 0 && heapPercent >= guardPercent ) {
      int left = runs.size() - over.size();
      // CWDI-454: a run with a learned need goes over its share only once it holds more than that need
      List<Candidate> overShare = runs.stream()
        .filter( c -> c.limitBytes() <= 0 && c.estimateBytes() > Math.max( shareBytes, c.needBytes() ) )
        .sorted( Comparator.comparingLong( Candidate::estimateBytes ).thenComparing( Candidate::began,
          Comparator.nullsFirst( Comparator.naturalOrder() ) ).reversed() ).toList();
      for ( Candidate c : overShare ) {
        if ( left <= 1 ) {
          break; // a run alone is only ever stopped to protect the worker
        }
        over.add( overShare( c, heapPercent, shareBytes ) );
        left--;
      }
    }
    if ( !over.isEmpty() ) {
      return over;
    }
    if ( !protectAllowed ) {
      return List.of();
    }
    Decision d = choose( runs, heapPercent, guardPercent );
    // CWDI-452: stopping a run that holds almost nothing frees nothing; the memory is somewhere the estimate can't see
    return d == null || d.run().estimateBytes() < floorBytes ? List.of() : List.of( d );
  }

  private static Decision overShare( Candidate c, int heapPercent, long shareBytes ) {
    String more = c.needBytes() > shareBytes ? "more than the " + size( c.needBytes() ) + " its earlier runs needed"
      : "more than its share of " + size( shareBytes );
    return new Decision( c, "The run was stopped: the worker was nearly out of memory (" + heapPercent
      + "% full after garbage collection) and this run, which has no memory limit, held about "
      + size( c.estimateBytes() ) + ", " + more + ". Set a memory limit on the "
      + "pipeline, or run it when the worker is less busy.", SHARE_CODE );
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
    start( log, setting, null, null, null, 1, transformations, jobs );
  }

  /** Starts the guard with its CWDI-450 settings: the default limit, the check period and the worker's slots. */
  static synchronized void start( LogChannelInterface log, String setting, String defaultLimitSetting,
                                  String periodSetting, String rampSetting, int workerSlots,
                                  TransformationMap transformations, JobMap jobs ) {
    stop();
    int guardPercent = percent( setting, log );
    if ( guardPercent == 0 ) {
      log.logBasic( "The memory guard is off (" + PERCENT_SETTING + "=0)" );
      return;
    }
    long budgetMb = Runtime.getRuntime().maxMemory() / 100 * guardPercent >> 20;
    log.logBasic( "The memory guard stops a run over its own memory limit, or the largest run when the heap is "
      + guardPercent + "% full after garbage collection; it takes a run only if its limit fits the " + budgetMb
      + " MB memory budget the runs going leave (checked every " + period( periodSetting ) + " ms"
      + ( limitBytes( defaultLimitSetting ) > 0 ? ", runs without a limit get " + ( limitBytes( defaultLimitSetting ) >> 20 )
      + " MB" : "" ) + ( ramp( rampSetting ) > 0 ? ", runs without a limit start at least " + period( periodSetting )
      + " ms apart while one is under " + ramp( rampSetting ) + " ms old" : "" ) + ")" );
    loop = Executors.newSingleThreadScheduledExecutor( r -> {
      Thread t = new Thread( r, "tray-memory-guard" );
      t.setDaemon( true );
      return t;
    } );
    long period = period( periodSetting );
    periodMs = period;
    rampMs = ramp( rampSetting );
    resetRamp();
    defaultLimitBytes = limitBytes( defaultLimitSetting );
    slots = Math.max( 1, workerSlots );
    loop.scheduleWithFixedDelay( () -> look( log, guardPercent, transformations, jobs ), period, period,
      TimeUnit.MILLISECONDS );
    watchedTransformations = transformations;
    watchedJobs = jobs;
    activePercent = guardPercent;
  }

  static synchronized void stop() {
    activePercent = 0;
    resetRamp();
    defaultLimitBytes = 0;
    resetReservations();
    watchedTransformations = null;
    watchedJobs = null;
    if ( loop != null ) {
      loop.shutdownNow();
      loop = null;
    }
  }

  /** The last count of lines per channel and when it was made: admissions in a burst share one pass (CWDI-647). */
  private static volatile Object[] lastLines = { 0L, Map.of() };
  static final long LINES_FRESH_MS = 250;

  @SuppressWarnings( "unchecked" )
  private static Map<String, Integer> linesNow() {
    Object[] last = lastLines;
    long now = System.nanoTime();
    if ( now - (long) last[ 0 ] < LINES_FRESH_MS * 1_000_000L && !( (Map<String, Integer>) last[ 1 ] ).isEmpty() ) {
      return (Map<String, Integer>) last[ 1 ];
    }
    Map<String, Integer> lines = MemoryEstimate.linesPerChannel( org.pentaho.di.core.logging.KettleLogStore.getAppender() );
    lastLines = new Object[] { now, lines };
    return lines;
  }

  /** Releases the ended runs Carte holds and says how many (CWDI-647). Replaced in tests. */
  static volatile java.util.function.ToIntBiFunction<TransformationMap, JobMap> releaser = MemoryGuard::releaseEnded;

  /**
   * Releases Carte's ended runs at once, their logs moved to files (CWDI-645). Only while that store runs: with
   * {@code TRAY_RUN_LOG_FILE_HOURS=0} an ended run's log is only in the buffer, and Tray may not have kept it yet.
   */
  static int releaseEnded( TransformationMap transformations, JobMap jobs ) {
    return EndedRuns.running() == null ? 0 : EndedRuns.releaseAllNow( transformations, jobs );
  }
  /** The heap figure. Replaced in tests. */
  static volatile java.util.function.IntSupplier heapFigure = MemoryGuard::heapPercent;
  /** When the guard last released ended runs (CWDI-647). */
  private static long lastRelease;

  /**
   * Whether to release ended runs before stopping a running one (CWDI-647): the heap is at the guard, no run is over a
   * limit of its own (those are stopped anyway), and the last release was a pause ago, so a collection has shown what
   * it freed.
   */
  static boolean releaseFirst( List<Candidate> runs, int heapPercent, int guardPercent, long nowMs, long lastReleaseMs ) {
    return guardPercent > 0 && heapPercent >= guardPercent && nowMs - lastReleaseMs >= PAUSE_MS
      && runs.stream().noneMatch( c -> c.overBy() > 0 );
  }

  static void look( LogChannelInterface log, int guardPercent, TransformationMap transformations, JobMap jobs ) {
    try {
      List<Candidate> runs = candidates( transformations, jobs );
      notePeaks( runs ); // CWDI-454
      int heap = heapFigure.getAsInt();
      long now = System.currentTimeMillis();
      if ( releaseFirst( runs, heap, guardPercent, now, lastRelease ) ) {
        int released = releaser.applyAsInt( transformations, jobs );
        if ( released > 0 ) {
          lastRelease = now;
          System.gc(); // NOSONAR: the next look must see what the release freed
          if ( log != null ) {
            log.logMinimal( "WARN memory guard: heap after garbage collection " + heap + "%: released " + released
              + " ended run(s) (their logs are kept in files) instead of stopping a running one" );
          }
          return; // the next look sees what that freed, and stops a run only if it wasn't enough
        }
      }
      overStreak = heap > STUCK_PERCENT ? overStreak + 1 : 0;
      boolean protectAllowed = protectAllowed( now, lastStop, unwinding( now )[ 1 ] > 0, overStreak );
      long budget = Runtime.getRuntime().maxMemory() / 100 * guardPercent;
      long share = budget / Math.max( 1, slots );
      for ( Decision d : decide( runs, heap, guardPercent, share, budget / 20, protectAllowed ) ) {
        if ( stop( d, heap, log ) ) {
          unwinding( d.run().run(), d.run().estimateBytes(), now );
          if ( d.protects() ) {
            lastStop = now; // only a stop that protects the worker starts the pause
          }
        }
      }
    } catch ( RuntimeException | LinkageError e ) {
      // the guard never breaks the worker; it looks again next time
    }
  }

  /**
   * The runs Tray sent that are still going, with their estimates and limits. An estimate counts the run's logging
   * memory too (CWDI-647): its lines in Kettle's log buffer, and a job's tracker entries and result text.
   */
  static List<Candidate> candidates( TransformationMap transformations, JobMap jobs ) {
    List<Trans> trans = new ArrayList<>();
    for ( CarteObjectEntry e : transformations.getTransformationObjects() ) {
      Trans t = transformations.getTransformation( e );
      String jobId = t == null ? null : t.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && t.isRunning() && !t.isStopped() && stoppedWhy( t ) == null ) {
        trans.add( t );
      }
    }
    List<Job> going = new ArrayList<>();
    for ( CarteObjectEntry e : jobs.getJobObjects() ) {
      Job j = jobs.getJob( e );
      String jobId = j == null ? null : j.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && j.isActive() && !j.isStopped() && stoppedWhy( j ) == null ) {
        going.add( j );
      }
    }
    if ( trans.isEmpty() && going.isEmpty() ) {
      return List.of();
    }
    Map<String, Integer> lines = linesNow();
    List<Candidate> out = new ArrayList<>();
    for ( Trans t : trans ) {
      long log = MemoryEstimate.logBytes( t.getLogChannelId(), lines );
      out.add( new Candidate( t, t.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ), instant( t.getCurrentDate() ),
        MemoryEstimate.of( t ) + log, limitOr( limitBytes( t.getVariable( LIMIT_VARIABLE ) ), defaultLimitBytes ), log,
        limitBytes( t.getVariable( NEED_VARIABLE ) ) ) );
    }
    for ( Job j : going ) {
      long log = MemoryEstimate.logBytes( j, lines );
      out.add( new Candidate( j, j.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ), instant( j.getCurrentDate() ),
        MemoryEstimate.of( j ) + log, limitOr( limitBytes( j.getVariable( LIMIT_VARIABLE ) ), defaultLimitBytes ), log,
        limitBytes( j.getVariable( NEED_VARIABLE ) ) ) );
    }
    return out;
  }

  /** Each run's peak so far: run Carte holds → [when it began (ms), the most it held]. */
  private static final Map<Object, long[]> PEAKS = Collections.synchronizedMap( new WeakHashMap<>() );

  /** Keeps the most each run was seen to hold (CWDI-454); Tray learns from it what the pipeline needs. */
  static void notePeaks( List<Candidate> runs ) {
    for ( Candidate c : runs ) {
      long began = c.began() == null ? Long.MIN_VALUE : c.began().toEpochMilli();
      PEAKS.merge( c.run(), new long[] { began, c.estimateBytes() },
        ( old, now ) -> old[ 0 ] != now[ 0 ] ? now : new long[] { began, Math.max( old[ 1 ], now[ 1 ] ) } );
    }
  }

  /** The most the guard saw the run hold since it began; -1 when it never looked at this run. */
  static long peak( Object run, Instant began ) {
    long[] p = run == null ? null : PEAKS.get( run );
    if ( p == null || p[ 0 ] != ( began == null ? Long.MIN_VALUE : began.toEpochMilli() ) ) {
      return -1;
    }
    return p[ 1 ];
  }

  /** The Tray jobs whose runs are in Carte's maps and have finished (CWDI-529). */
  static java.util.Set<String> ended( TransformationMap transformations, JobMap jobs ) {
    java.util.Set<String> out = new java.util.HashSet<>();
    for ( CarteObjectEntry e : transformations.getTransformationObjects() ) {
      Trans t = transformations.getTransformation( e );
      String jobId = t == null ? null : t.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && t.isFinished() ) {
        out.add( jobId );
      }
    }
    for ( CarteObjectEntry e : jobs.getJobObjects() ) {
      Job j = jobs.getJob( e );
      String jobId = j == null ? null : j.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE );
      if ( jobId != null && j.isFinished() ) {
        out.add( jobId );
      }
    }
    return out;
  }

  /** Notes why, then stops the run as Kettle stops any run. */
  static boolean stop( Decision d, int heapPercent, LogChannelInterface log ) {
    Object run = d.run().run();
    STOPPED.put( run, d.message() );
    STOPPED_CODE.put( run, d.code() );
    if ( log != null ) {
      // Kettle's log has no warning level; this line starts with WARN so it can be found
      log.logMinimal( "WARN memory guard: stopping Tray job " + d.run().trayJobId() + ": estimate about "
        + size( d.run().estimateBytes() ) + ( d.run().logBytes() > 0 ? " (of which logging about "
        + size( d.run().logBytes() ) + ")" : "" ) + ", limit " + ( d.run().limitBytes() > 0 ? size( d.run().limitBytes() )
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
