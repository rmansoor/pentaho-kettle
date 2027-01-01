/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.gui.JobTracker;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.logging.LoggingObject;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.job.Job;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/** The memory guard counts logging memory and frees ended runs first (CWDI-647). */
public class MemoryGuardLogTest {

  private static final long MB = 1L << 20;

  @BeforeClass
  public static void kettle() throws Exception {
    KettleEnvironment.init( false );
  }

  @After
  public void reset() {
    MemoryGuard.releaser = MemoryGuard::releaseEnded;
    MemoryGuard.heapFigure = MemoryGuard::heapPercent;
    MemoryGuard.resetPause();
  }

  @Test
  public void aRunsLinesInTheBufferAreCountedWithThoseOfItsSteps() {
    LoggingObject parent = new LoggingObject( new SimpleLoggingObject( "run", LoggingObjectType.TRANS, null ) );
    LogChannel run = new LogChannel( parent );
    LogChannel step = new LogChannel( new SimpleLoggingObject( "step", LoggingObjectType.STEP,
      new SimpleLoggingObject( "run", LoggingObjectType.TRANS, null ) {
        @Override
        public String getLogChannelId() {
          return run.getLogChannelId();
        }
      } ) );
    for ( int i = 0; i < 30; i++ ) {
      run.logBasic( "run line " + i );
      step.logBasic( "step line " + i );
    }
    Map<String, Integer> lines = MemoryEstimate.linesPerChannel( KettleLogStore.getAppender() );
    assertEquals( 30, (int) lines.get( run.getLogChannelId() ) );
    assertEquals( 60 * MemoryEstimate.LINE_BYTES, MemoryEstimate.logBytes( run.getLogChannelId(), lines ) );
  }

  @Test
  public void aJobsResultTextTrackerAndRowsAreCounted() {
    Job job = job( "t-1", 0, 1_000_000, 100 );
    long bytes = MemoryEstimate.logBytes( job, Map.of() );
    assertEquals( 2L * 1_000_000 + 100 * MemoryEstimate.TRACKER_BYTES, bytes );
  }

  /** Fails on the old code: a job's estimate was its running children's rows only, so this job was never over. */
  @Test
  public void aLoopingJobWhoseResultTextGrowsIsStoppedByItsLimit() {
    Job job = job( "t-loop", 64, 40 * 1_000_000, 0 ); // about 80 MB of result text
    TransformationMap transformations = mock( TransformationMap.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of() );
    JobMap jobs = jobs( job );
    List<MemoryGuard.Candidate> runs = MemoryGuard.candidates( transformations, jobs );
    assertEquals( 1, runs.size() );
    assertTrue( runs.get( 0 ).estimateBytes() > 64 * MB );
    assertEquals( runs.get( 0 ).estimateBytes(), runs.get( 0 ).logBytes() );
    List<MemoryGuard.Decision> stop = MemoryGuard.decide( runs, 10, 85, true );
    assertEquals( 1, stop.size() );
    assertEquals( MemoryGuard.ERROR_CODE, stop.get( 0 ).code() );
  }

  @Test
  public void withEndedRunsToReleaseAFullHeapStopsNothing() {
    Job big = job( "t-big", 0, 0, 20_000_000 ); // about 9 GB by its tracker: the largest run
    AtomicInteger released = new AtomicInteger();
    MemoryGuard.releaser = ( t, j ) -> {
      released.incrementAndGet();
      return 3;
    };
    MemoryGuard.heapFigure = () -> 92;
    LogChannelInterface log = mock( LogChannelInterface.class );
    MemoryGuard.look( log, 85, noTransformations(), jobs( big ) );
    assertEquals( 1, released.get() );
    verify( big, never() ).stopAll();
    assertNull( MemoryGuard.stoppedWhy( big ) );
    verify( log ).logMinimal( org.mockito.ArgumentMatchers.contains( "released 3 ended run(s)" ) );

    // a moment later the heap is still full: no second release within the pause, so the largest run is stopped
    MemoryGuard.look( log, 85, noTransformations(), jobs( big ) );
    assertEquals( 1, released.get() );
    verify( big ).stopAll();
    assertNotNull( MemoryGuard.stoppedWhy( big ) );
  }

  @Test
  public void withNothingToReleaseTheGuardStopsAsBefore() {
    Job big = job( "t-big2", 0, 0, 20_000_000 );
    MemoryGuard.releaser = ( t, j ) -> 0;
    MemoryGuard.heapFigure = () -> 92;
    MemoryGuard.look( mock( LogChannelInterface.class ), 85, noTransformations(), jobs( big ) );
    verify( big ).stopAll();
  }

  @Test
  public void releaseFirstOnlyWhenTheHeapIsFullAndNoRunIsOverItsOwnLimit() {
    MemoryGuard.Candidate fine = new MemoryGuard.Candidate( new Object(), "a", null, 10 * MB, 0 );
    MemoryGuard.Candidate over = new MemoryGuard.Candidate( new Object(), "b", null, 100 * MB, 50 * MB );
    assertTrue( MemoryGuard.releaseFirst( List.of( fine ), 90, 85, 100_000, 0 ) );
    assertTrue( "nothing running", MemoryGuard.releaseFirst( List.of(), 90, 85, 100_000, 0 ) );
    assertFalse( "heap below the guard", MemoryGuard.releaseFirst( List.of( fine ), 80, 85, 100_000, 0 ) );
    assertFalse( "guard off", MemoryGuard.releaseFirst( List.of( fine ), 90, 0, 100_000, 0 ) );
    assertFalse( "a run over its limit is stopped anyway", MemoryGuard.releaseFirst( List.of( fine, over ), 90, 85,
      100_000, 0 ) );
    assertFalse( "within the pause", MemoryGuard.releaseFirst( List.of( fine ), 90, 85, 100_000,
      100_000 - MemoryGuard.PAUSE_MS + 1 ) );
  }

  @Test
  public void withoutTheLogFileStoreNothingIsReleased() {
    EndedRuns.use( null );
    assertEquals( 0, MemoryGuard.releaseEnded( noTransformations(), mock( JobMap.class ) ) );
  }

  // ---- helpers ----

  private static Job job( String trayJobId, int limitMb, int resultChars, int trackerItems ) {
    Job job = mock( Job.class );
    when( job.getVariable( anyString() ) ).thenReturn( null );
    when( job.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ) ).thenReturn( trayJobId );
    when( job.getVariable( MemoryGuard.LIMIT_VARIABLE ) ).thenReturn( limitMb > 0 ? String.valueOf( limitMb ) : null );
    when( job.isActive() ).thenReturn( true );
    when( job.getLogChannelId() ).thenReturn( "no-such-channel-" + trayJobId );
    Result result = mock( Result.class );
    when( result.getLogText() ).thenReturn( "x".repeat( resultChars ) );
    when( job.getResult() ).thenReturn( result );
    JobTracker tracker = mock( JobTracker.class );
    when( tracker.getTotalNumberOfItems() ).thenReturn( trackerItems );
    when( job.getJobTracker() ).thenReturn( tracker );
    return job;
  }

  private static JobMap jobs( Job job ) {
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry e = new CarteObjectEntry( "loop", "c-" + job.hashCode() );
    when( jobs.getJobObjects() ).thenReturn( List.of( e ) );
    when( jobs.getJob( e ) ).thenReturn( job );
    return jobs;
  }

  private static TransformationMap noTransformations() {
    TransformationMap transformations = mock( TransformationMap.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of() );
    return transformations;
  }
}
