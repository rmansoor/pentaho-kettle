/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.Test;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;

public class RunUsageTest {

  @Test
  public void aSubTransformationCountsTowardsTheJobCarteHolds() {
    Job top = mock( Job.class );
    Job sub = mock( Job.class );
    Trans inner = mock( Trans.class );
    Trans mapping = mock( Trans.class );
    when( sub.getParentJob() ).thenReturn( top );
    when( inner.getParentJob() ).thenReturn( sub );
    when( mapping.getParentTrans() ).thenReturn( inner );
    assertSame( top, RunUsage.root( mapping ) );
    assertSame( top, RunUsage.root( top ) );
  }

  @Test
  public void eachThreadCountsOnceWithItsLastFigures() {
    Object run = new Object();
    Instant began = Instant.parse( "2026-12-22T10:00:00Z" );
    RunUsage.note( run, 1, began.plusSeconds( 1 ), 2_000_000L, 100 );
    RunUsage.note( run, 2, began.plusSeconds( 2 ), 3_000_000L, 50 );
    RunUsage.note( run, 1, began.plusSeconds( 3 ), 4_000_000L, 300 ); // same thread again: replaces, isn't added
    RunUsage.Figures f = RunUsage.of( run, began );
    assertEquals( 7, f.cpuMs );
    assertEquals( 350, f.allocatedBytes );
  }

  @Test
  public void figuresFromBeforeTheRunBeganAreLeftOut() {
    Object run = new Object();
    Instant began = Instant.parse( "2026-12-22T10:00:00Z" );
    RunUsage.note( run, 1, began.minusSeconds( 60 ), 9_000_000L, 900 ); // the run's previous start
    assertNull( RunUsage.of( run, began ) );
    RunUsage.note( run, 2, began.plusSeconds( 1 ), 1_000_000L, 10 );
    assertEquals( 10, RunUsage.of( run, began ).allocatedBytes );
    assertNull( RunUsage.of( new Object(), began ) );
  }

  @Test
  public void theCurrentThreadsFiguresAreNoted() {
    Object run = new Object();
    Instant began = Instant.now().minusSeconds( 1 );
    byte[][] keep = new byte[ 64 ][];
    for ( int i = 0; i < keep.length; i++ ) {
      keep[ i ] = new byte[ 16_384 ];
    }
    RunUsage.noteCurrentThread( run );
    RunUsage.Figures f = RunUsage.of( run, began );
    assertEquals( true, f.allocatedBytes > keep.length * 16_384L );
  }

  /** CWDI-454: the most the memory guard saw the run hold goes with its figures. */
  @Test
  public void theGuardsPeakGoesWithTheFigures() {
    Object run = new Object();
    Instant began = Instant.parse( "2026-12-22T10:00:00Z" );
    RunUsage.note( run, 1, began.plusSeconds( 1 ), 2_000_000L, 100 );
    assertEquals( -1, RunUsage.of( run, began ).peakHeldBytes );
    assertEquals( false, RunUsage.of( run, began ).toJson().containsKey( "peakHeldBytes" ) );
    MemoryGuard.notePeaks( List.of( new MemoryGuard.Candidate( run, "p", began, 5_000_000L, 0 ) ) );
    assertEquals( 5_000_000L, RunUsage.of( run, began ).peakHeldBytes );
    assertEquals( 5_000_000L, RunUsage.of( run, began ).toJson().get( "peakHeldBytes" ) );
  }
}
