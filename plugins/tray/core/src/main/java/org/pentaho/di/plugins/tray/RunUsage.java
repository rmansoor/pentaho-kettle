/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;

/**
 * Each run's own processor time and allocated memory (CWDI-368), so Tray need not estimate them from the whole
 * worker's figures.
 * <p>
 * A step thread reports when its step finishes, and a job's thread when the job finishes: each in its own thread, so
 * the JVM's per-thread counters say what that thread used. Sub-transformations and sub-jobs count towards the run
 * Carte holds. Each thread counts once, with its last figures, so a thread that reports twice (a sub-job run in its
 * parent's thread) isn't added twice. Not counted: the threads that prepare and initialise a transformation, and
 * parallel job entries' own threads (their transformations' steps are counted).
 * <p>
 * A run started again keeps the same object: figures noted before it began are left out and dropped.
 */
final class RunUsage {

  /** What a run used; null fields are figures the JVM couldn't give. */
  static final class Figures {
    final long cpuMs;
    final long allocatedBytes;
    /** The most the memory guard saw the run hold (CWDI-454); -1 when it never looked at it. An estimate. */
    final long peakHeldBytes;

    Figures( long cpuMs, long allocatedBytes ) {
      this( cpuMs, allocatedBytes, -1 );
    }

    Figures( long cpuMs, long allocatedBytes, long peakHeldBytes ) {
      this.cpuMs = cpuMs;
      this.allocatedBytes = allocatedBytes;
      this.peakHeldBytes = peakHeldBytes;
    }

    Map<String, Object> toJson() {
      Map<String, Object> m = new HashMap<>();
      m.put( "cpuMs", cpuMs );
      m.put( "allocatedBytes", allocatedBytes );
      if ( peakHeldBytes >= 0 ) {
        m.put( "peakHeldBytes", peakHeldBytes );
      }
      return m;
    }
  }

  private static final class ThreadFigures {
    final Instant at;
    final long cpuNanos;
    final long allocatedBytes;

    ThreadFigures( Instant at, long cpuNanos, long allocatedBytes ) {
      this.at = at;
      this.cpuNanos = cpuNanos;
      this.allocatedBytes = allocatedBytes;
    }
  }

  /** Run Carte holds → thread id → that thread's last figures. */
  private static final Map<Object, Map<Long, ThreadFigures>> RUNS = Collections.synchronizedMap( new WeakHashMap<>() );

  private RunUsage() {
  }

  /** The current thread did work for this transformation or job; call from that thread. */
  static void noteCurrentThread( Object run ) {
    com.sun.management.ThreadMXBean mx = bean();
    if ( mx == null || run == null ) {
      return;
    }
    long cpu = mx.getCurrentThreadCpuTime();
    long allocated = mx.getCurrentThreadAllocatedBytes();
    if ( cpu < 0 || allocated < 0 ) {
      return;
    }
    note( root( run ), Thread.currentThread().getId(), new ThreadFigures( Instant.now(), cpu, allocated ) );
  }

  static void note( Object root, long threadId, Instant at, long cpuNanos, long allocatedBytes ) {
    note( root, threadId, new ThreadFigures( at, cpuNanos, allocatedBytes ) );
  }

  private static void note( Object root, long threadId, ThreadFigures f ) {
    synchronized ( RUNS ) {
      RUNS.computeIfAbsent( root, k -> new HashMap<>() ).put( threadId, f );
    }
  }

  /** What the run used since it began; null when nothing was noted. */
  static Figures of( Object run, Instant began ) {
    synchronized ( RUNS ) {
      Map<Long, ThreadFigures> threads = RUNS.get( run );
      if ( threads == null ) {
        return null;
      }
      if ( began != null ) {
        threads.values().removeIf( f -> f.at.isBefore( began ) );
      }
      if ( threads.isEmpty() ) {
        return null;
      }
      long cpu = 0;
      long allocated = 0;
      for ( ThreadFigures f : threads.values() ) {
        cpu += f.cpuNanos;
        allocated += f.allocatedBytes;
      }
      return new Figures( cpu / 1_000_000L, allocated, MemoryGuard.peak( run, began ) );
    }
  }

  /** The run Carte holds that this transformation or job is part of. */
  static Object root( Object run ) {
    Object r = run;
    for ( int depth = 0; depth < 64; depth++ ) {
      Object parent = null;
      if ( r instanceof Trans t ) {
        parent = t.getParentJob() != null ? t.getParentJob() : t.getParentTrans();
      } else if ( r instanceof Job j ) {
        parent = j.getParentJob() != null ? j.getParentJob() : j.getParentTrans();
      }
      if ( parent == null ) {
        return r;
      }
      r = parent;
    }
    return r;
  }

  private static com.sun.management.ThreadMXBean bean() {
    try {
      if ( ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean mx
        && mx.isCurrentThreadCpuTimeSupported() && mx.isThreadCpuTimeEnabled()
        && mx.isThreadAllocatedMemorySupported() && mx.isThreadAllocatedMemoryEnabled() ) {
        return mx;
      }
    } catch ( RuntimeException | LinkageError e ) {
      // no per-thread figures in this JVM: Tray keeps estimating
    }
    return null;
  }
}
