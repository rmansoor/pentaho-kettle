/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Test;

public class BackoffTest {

  @Test
  public void doublesFrom2sUpTo5MinutesWithJitter() {
    Backoff b = new Backoff( 2_000, 300_000, new Random( 42 ) );
    long[] steps = { 2_000, 4_000, 8_000, 16_000, 32_000, 64_000, 128_000, 256_000, 300_000, 300_000 };
    for ( long step : steps ) {
      long d = b.next();
      assertTrue( d + " should be in [" + step / 2 + ", " + step + "]", d >= step / 2 && d <= step );
    }
  }

  @Test
  public void resetStartsOver() {
    Backoff b = new Backoff( 2_000, 300_000, new Random( 1 ) );
    for ( int i = 0; i < 10; i++ ) {
      b.next();
    }
    b.reset();
    assertTrue( b.next() <= 2_000 );
  }

  @Test
  public void neverOverflows() {
    Backoff b = new Backoff( 2_000, 300_000, new Random( 3 ) );
    for ( int i = 0; i < 100; i++ ) {
      long d = b.next();
      assertTrue( d > 0 && d <= 300_000 );
    }
  }
}
