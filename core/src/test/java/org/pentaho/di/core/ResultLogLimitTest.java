/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

/** CWDI-644: a Result's log text is capped at 4 MB (1,048,576 characters) when nothing is set. */
public class ResultLogLimitTest {

  private static final String PASS;

  static {
    StringBuilder b = new StringBuilder();
    for ( int i = 0; i < 200; i++ ) {
      b.append( "2026/12/31 12:00:00 - step 3.0 - Processed 10000 rows from SALES_FACT, batch 42, elapsed 1234 ms\n" );
    }
    PASS = b.toString();
  }

  @After
  public void clear() {
    System.clearProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB );
  }

  /** The research's LogGrowth repro: 6,000 passes appended to one result ran a 64 MB heap out of memory. */
  @Test
  public void unsetMeansFourMegabytes() {
    System.clearProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB );
    Result result = new Result();
    for ( int i = 0; i < 6_000; i++ ) {
      result.appendLogText( PASS );
    }
    assertEquals( 4 * 1024 * 1024 / 4, result.getLogText().length() );
    assertTrue( result.getLogText().endsWith( "elapsed 1234 ms\n" ) );
  }

  @Test
  public void minusOneStillMeansUnlimited() {
    System.setProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB, "-1" );
    Result result = new Result();
    for ( int i = 0; i < 100; i++ ) {
      result.appendLogText( PASS );
    }
    assertEquals( 100 * PASS.length(), result.getLogText().length() );
  }

  @Test
  public void releaseLogTextEmptiesIt() {
    Result result = new Result();
    result.appendLogText( PASS );
    Result clone = result.clone();
    result.releaseLogText();
    assertEquals( 0, result.getLogText().length() );
    assertEquals( PASS, clone.getLogText() );
  }
}
