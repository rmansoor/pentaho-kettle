/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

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
