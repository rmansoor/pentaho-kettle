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

import java.util.Random;

/**
 * Exponential backoff with jitter: 2 s, 4 s, 8 s ... up to 5 minutes, each delay drawn between half and all of the
 * step, so a fleet of workers that lost Tray at the same moment doesn't come back at the same moment.
 */
class Backoff {

  static final long DEFAULT_MIN_MS = 2_000L;
  static final long DEFAULT_MAX_MS = 5 * 60_000L;

  private final long minMs;
  private final long maxMs;
  private final Random random;
  private int attempt;

  Backoff() {
    this( DEFAULT_MIN_MS, DEFAULT_MAX_MS, new Random() );
  }

  Backoff( long minMs, long maxMs, Random random ) {
    this.minMs = minMs;
    this.maxMs = maxMs;
    this.random = random;
  }

  /** The next delay in milliseconds. */
  synchronized long next() {
    long step = minMs << Math.min( attempt, 30 );
    if ( step <= 0 || step > maxMs ) {
      step = maxMs;
    }
    attempt++;
    long half = step / 2;
    return half + (long) ( random.nextDouble() * ( step - half ) );
  }

  synchronized void reset() {
    attempt = 0;
  }
}
