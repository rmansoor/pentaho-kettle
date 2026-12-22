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
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What a heartbeat can't read from Kettle itself (CWDI-341): when a run really ended, and which runs are still being
 * started for Tray.
 * <p>
 * Kettle's log date of a run is only its end when a log table is written. So the end is noted when Kettle says the run
 * has finished, and a run that is started again gets a new one.
 * <p>
 * A run that Tray sent counts as busy from the moment it is in Carte's list, while its file is prepared. Otherwise Tray
 * could see the slot as free between the heartbeat that reports the run and the one that shows it running.
 */
final class RunEnds {

  /** How long a job still counts as starting after Kettle took it, until its thread has begun. */
  static final long JOB_START_GRACE_MS = 60_000;

  private static final Map<Object, Instant> ENDS = Collections.synchronizedMap( new WeakHashMap<>() );
  /** carteId → until when it counts as starting (Long.MAX_VALUE: until the start returns). */
  private static final Map<String, Long> STARTING = new ConcurrentHashMap<>();

  private RunEnds() {
  }

  /** Kettle says the transformation or job has finished. */
  static void ended( Object run, Instant at ) {
    ENDS.put( run, at );
  }

  /** When it last ended, if that was after it began; null otherwise. */
  static Instant endOf( Object run, Instant began ) {
    Instant end = ENDS.get( run );
    return end == null || began != null && end.isBefore( began ) ? null : end;
  }

  /** A run Tray sent is about to be added to Carte's list. */
  static void starting( String carteId ) {
    STARTING.put( carteId, Long.MAX_VALUE );
  }

  /** The start returned: a transformation runs now; a job's thread may need a moment, at most {@code graceMs}. */
  static void started( String carteId, long graceMs ) {
    if ( graceMs <= 0 ) {
      STARTING.remove( carteId );
    } else {
      STARTING.put( carteId, System.currentTimeMillis() + graceMs );
    }
  }

  /** True while the run is being started and Kettle doesn't call it running yet. */
  static boolean isStarting( String carteId, String status ) {
    Long until = STARTING.get( carteId );
    if ( until == null ) {
      return false;
    }
    boolean waiting = status == null || status.startsWith( "Waiting" ) || status.startsWith( "Preparing" )
      || status.startsWith( "Initializing" );
    if ( !waiting && until != Long.MAX_VALUE || until < System.currentTimeMillis() ) {
      STARTING.remove( carteId, until );
      return false;
    }
    return waiting;
  }

  /** For tests. */
  static void reset() {
    ENDS.clear();
    STARTING.clear();
  }
}
