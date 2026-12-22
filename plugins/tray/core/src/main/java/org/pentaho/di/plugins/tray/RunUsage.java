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

    Figures( long cpuMs, long allocatedBytes ) {
      this.cpuMs = cpuMs;
      this.allocatedBytes = allocatedBytes;
    }

    Map<String, Object> toJson() {
      Map<String, Object> m = new HashMap<>();
      m.put( "cpuMs", cpuMs );
      m.put( "allocatedBytes", allocatedBytes );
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
      return new Figures( cpu / 1_000_000L, allocated );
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
