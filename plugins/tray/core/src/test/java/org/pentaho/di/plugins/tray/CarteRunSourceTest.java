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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import org.junit.Test;
import org.pentaho.di.core.Const;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

public class CarteRunSourceTest {

  private static final Instant STARTED = Instant.parse( "2026-12-10T10:00:00Z" );
  private static final Instant ENDED = Instant.parse( "2026-12-10T10:05:00Z" );

  @Test
  public void runTimesComeFromWhenTheRunRanNotTheLogDateRange() {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry t = new CarteObjectEntry( "load_dw", "t-1" );
    CarteObjectEntry j = new CarteObjectEntry( "nightly", "j-1" );
    Trans trans = mock( Trans.class );
    Job job = mock( Job.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( t ) );
    when( transformations.getTransformation( t ) ).thenReturn( trans );
    when( jobs.getJobObjects() ).thenReturn( List.of( j ) );
    when( jobs.getJob( j ) ).thenReturn( job );

    // Without a log table Kettle's date range runs from 1900 to the start: neither is when the run ran.
    when( trans.getStartDate() ).thenReturn( Const.MIN_DATE );
    when( trans.getEndDate() ).thenReturn( Date.from( STARTED ) );
    when( trans.getCurrentDate() ).thenReturn( Date.from( STARTED ) );
    when( trans.getLogDate() ).thenReturn( Date.from( ENDED ) );
    when( trans.isFinishedOrStopped() ).thenReturn( true );
    when( trans.getStatus() ).thenReturn( "Finished" );
    when( job.getStartDate() ).thenReturn( Const.MIN_DATE );
    when( job.getCurrentDate() ).thenReturn( Date.from( STARTED ) );
    when( job.getLogDate() ).thenReturn( Date.from( STARTED ) );
    when( job.getStatus() ).thenReturn( "Running" );

    List<WorkerSnapshot.Run> runs = new CarteRunSource( transformations, jobs ).currentRuns();
    assertEquals( 2, runs.size() );
    assertEquals( STARTED, runs.get( 0 ).startedAt );
    assertEquals( ENDED, runs.get( 0 ).endedAt );
    assertEquals( STARTED, runs.get( 1 ).startedAt );
    assertNull( "still running: no end yet", runs.get( 1 ).endedAt );
  }

  @Test
  public void aStoppedRunIsNotCalledFinished() {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry t = new CarteObjectEntry( "load_dw", "t-1" );
    CarteObjectEntry j = new CarteObjectEntry( "nightly", "j-1" );
    Trans trans = mock( Trans.class );
    Job job = mock( Job.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( t ) );
    when( transformations.getTransformation( t ) ).thenReturn( trans );
    when( jobs.getJobObjects() ).thenReturn( List.of( j ) );
    when( jobs.getJob( j ) ).thenReturn( job );
    when( trans.getStatus() ).thenReturn( "Finished" );
    when( trans.isStopped() ).thenReturn( true );
    when( job.getStatus() ).thenReturn( "Finished" );
    when( job.isStopped() ).thenReturn( true );
    CarteRunSource source = new CarteRunSource( transformations, jobs );
    assertEquals( "Stopped", source.currentRuns().get( 0 ).status );
    assertEquals( "Stopped", source.currentRuns().get( 1 ).status );

    // Kettle also stops the other steps when one fails.
    when( trans.getStatus() ).thenReturn( "Finished (with errors)" );
    when( trans.getErrors() ).thenReturn( 1 );
    assertEquals( "Finished (with errors)", source.currentRuns().get( 0 ).status );
  }

  @Test
  public void aRunThatHasNotBegunHasNoStart() {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry t = new CarteObjectEntry( "waiting", "t-2" );
    Trans trans = mock( Trans.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( t ) );
    when( transformations.getTransformation( t ) ).thenReturn( trans );
    when( jobs.getJobObjects() ).thenReturn( Collections.emptyList() );
    when( trans.getStatus() ).thenReturn( "Waiting" );

    WorkerSnapshot.Run run = new CarteRunSource( transformations, jobs ).currentRuns().get( 0 );
    assertNull( run.startedAt );
    assertNull( run.endedAt );
  }

  // ---- CWDI-341

  @org.junit.After
  public void forget() {
    RunEnds.reset();
  }

  private static Trans endedTrans( Instant began, Instant logDate ) {
    Trans trans = mock( Trans.class );
    when( trans.getCurrentDate() ).thenReturn( Date.from( began ) );
    when( trans.getLogDate() ).thenReturn( Date.from( logDate ) );
    when( trans.isFinishedOrStopped() ).thenReturn( true );
    when( trans.getStatus() ).thenReturn( "Finished (with errors)" );
    when( trans.getErrors() ).thenReturn( 1 );
    return trans;
  }

  private static CarteRunSource holding( Trans trans ) {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry t = new CarteObjectEntry( "load_dw", "t-1" );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( t ) );
    when( transformations.getTransformation( t ) ).thenReturn( trans );
    when( jobs.getJobObjects() ).thenReturn( Collections.emptyList() );
    return new CarteRunSource( transformations, jobs );
  }

  @Test
  public void aFailedRunEndsWhenKettleSaidSoNotWhenTheHeartbeatIsBuilt() {
    Instant failed = STARTED.plusSeconds( 13 );
    // Without a log table Kettle's log date isn't the end; here it is later, as a heartbeat's time would be.
    Trans trans = endedTrans( STARTED, failed.plusSeconds( 2 ) );
    RunEnds.ended( trans, failed );
    WorkerSnapshot.Run run = holding( trans ).currentRuns().get( 0 );
    assertEquals( failed, run.endedAt );
    assertEquals( "Finished (with errors)", run.status );
  }

  @Test
  public void anEndBeforeTheRunBeganAgainDoesNotCount() {
    Trans trans = endedTrans( STARTED, ENDED );
    RunEnds.ended( trans, STARTED.minusSeconds( 60 ) );
    assertEquals( "Kettle's own date, as before", ENDED, holding( trans ).currentRuns().get( 0 ).endedAt );
  }

  @Test
  public void aRunKettleStillCallsRunningHasNoEndYet() {
    Trans trans = endedTrans( STARTED, ENDED );
    RunEnds.ended( trans, ENDED );
    when( trans.isRunning() ).thenReturn( true );
    assertNull( holding( trans ).currentRuns().get( 0 ).endedAt );
  }

  @Test
  public void aRunTrayIsStartingHoldsItsSlotUntilItRuns() {
    Trans trans = mock( Trans.class );
    when( trans.getStatus() ).thenReturn( "Preparing executing" );
    CarteRunSource source = holding( trans );
    assertFalse( "not one of Tray's", source.currentRuns().get( 0 ).isActive() );

    RunEnds.starting( "t-1" );
    assertTrue( "being started for Tray", source.currentRuns().get( 0 ).isActive() );

    RunEnds.started( "t-1", 0 );
    assertFalse( "a start that failed while preparing doesn't hold the slot",
      source.currentRuns().get( 0 ).isActive() );
    when( trans.getStatus() ).thenReturn( "Running" );
    assertTrue( source.currentRuns().get( 0 ).isActive() );
  }

  @Test
  public void aJobHoldsItsSlotUntilItsThreadRunsIt() {
    RunEnds.starting( "j-1" );
    RunEnds.started( "j-1", RunEnds.JOB_START_GRACE_MS );
    assertTrue( "Kettle still says Waiting", RunEnds.isStarting( "j-1", "Waiting" ) );
    assertFalse( "running now: counted as running", RunEnds.isStarting( "j-1", "Running" ) );
    assertFalse( "and forgotten", RunEnds.isStarting( "j-1", "Waiting" ) );

    RunEnds.starting( "j-2" );
    RunEnds.started( "j-2", -1 );
    assertFalse( "a job whose start failed", RunEnds.isStarting( "j-2", "Waiting" ) );

    RunEnds.starting( "j-3" );
    RunEnds.started( "j-3", 1 );
    try {
      Thread.sleep( 5 );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
    assertFalse( "not for ever", RunEnds.isStarting( "j-3", "Waiting" ) );
  }

  /** CWDI-459: a run that didn't stop in a restart belongs to the old process: no longer reported. */
  @Test
  public void aRunHiddenByARestartIsNotReported() {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry t = new CarteObjectEntry( "load", "t-1" );
    Trans trans = mock( Trans.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( t ) );
    when( transformations.getTransformation( t ) ).thenReturn( trans );
    when( trans.getStatus() ).thenReturn( "Running" );
    try {
      CarteRunSource.hide( List.of( "t-1" ) );
      assertEquals( 0, new CarteRunSource( transformations, jobs ).currentRuns().size() );
    } finally {
      CarteRunSource.unhideAll();
    }
    assertEquals( 1, new CarteRunSource( transformations, jobs ).currentRuns().size() );
  }

  /** CWDI-458: an unsaved pipeline has no name; Tray refuses a run without one, and with it the whole heartbeat. */
  @Test
  public void aRunWithoutANameIsCalledByItsFileOrItsCarteId() {
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry unnamed = new CarteObjectEntry( "", "t-1" );
    CarteObjectEntry blank = new CarteObjectEntry( "  ", "t-2" );
    CarteObjectEntry none = new CarteObjectEntry( null, "j-1" );
    Trans fromFile = mock( Trans.class );
    Trans noFile = mock( Trans.class );
    Job job = mock( Job.class );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( unnamed, blank ) );
    when( transformations.getTransformation( unnamed ) ).thenReturn( fromFile );
    when( transformations.getTransformation( blank ) ).thenReturn( noFile );
    when( jobs.getJobObjects() ).thenReturn( List.of( none ) );
    when( jobs.getJob( none ) ).thenReturn( job );
    when( fromFile.getFilename() ).thenReturn( "/tmp/studio/unsaved.ktr" );
    when( fromFile.getStatus() ).thenReturn( "Finished (with errors)" );
    when( noFile.getStatus() ).thenReturn( "Finished (with errors)" );
    when( job.getStatus() ).thenReturn( "Finished" );
    List<WorkerSnapshot.Run> runs = new CarteRunSource( transformations, jobs ).currentRuns();
    assertEquals( "unsaved.ktr", runs.get( 0 ).name );
    assertEquals( "t-2", runs.get( 1 ).name );
    assertEquals( "j-1", runs.get( 2 ).name );
  }
}
