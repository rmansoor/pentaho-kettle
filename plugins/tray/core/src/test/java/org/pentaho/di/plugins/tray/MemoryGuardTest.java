/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.row.RowMeta;
import org.pentaho.di.core.row.value.ValueMetaInteger;
import org.pentaho.di.core.row.value.ValueMetaString;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.memgroupby.MemoryGroupByData;
import org.pentaho.di.trans.steps.rowgenerator.RowGeneratorMeta;
import org.pentaho.di.trans.steps.sort.SortRowsData;
import org.pentaho.di.trans.steps.sort.SortRowsMeta;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/** The per-run memory guard (CWDI-444). */
public class MemoryGuardTest {

  private static final long MB = 1L << 20;
  private static final Instant EARLY = Instant.parse( "2026-12-25T10:00:00Z" );
  private static final Instant LATE = Instant.parse( "2026-12-25T10:05:00Z" );

  @BeforeClass
  public static void kettle() throws Exception {
    KettleEnvironment.init( false );
  }

  private static MemoryGuard.Candidate run( String id, Instant began, long estimateMb, long limitMb ) {
    return new MemoryGuard.Candidate( new Object(), id, began, estimateMb * MB, limitMb * MB );
  }

  @Test
  public void aRunOverItsOwnLimitIsStoppedWhateverTheHeap() {
    MemoryGuard.Candidate small = run( "small", EARLY, 50, 0 );
    MemoryGuard.Candidate over = run( "over", EARLY, 1300, 1024 );
    MemoryGuard.Decision d = MemoryGuard.choose( List.of( small, over ), 10, 85 );
    assertSame( over, d.run() );
    assertEquals( "The run was stopped: it held about 1.3 GB, over its memory limit of 1.0 GB.", d.message() );
  }

  @Test
  public void theRunMostOverItsLimitGoesFirst() {
    MemoryGuard.Candidate a = run( "a", EARLY, 300, 200 );
    MemoryGuard.Candidate b = run( "b", EARLY, 900, 500 );
    assertSame( b, MemoryGuard.choose( List.of( a, b ), 10, 85 ).run() );
  }

  @Test
  public void aFullHeapStopsTheLargestRunAndSaysItWasntOverALimit() {
    MemoryGuard.Candidate small = run( "small", EARLY, 50, 0 );
    MemoryGuard.Candidate large = run( "large", EARLY, 900, 2048 );
    MemoryGuard.Decision d = MemoryGuard.choose( List.of( small, large ), 91, 85 );
    assertSame( large, d.run() );
    assertEquals( "The run was stopped to protect the worker: its memory was 91% full after garbage collection, and "
      + "this run held about 900 MB, the most of the runs here. It wasn't over a limit of its own.", d.message() );
  }

  @Test
  public void onATieTheRunThatStartedLastIsStopped() {
    MemoryGuard.Candidate first = run( "first", EARLY, 400, 0 );
    MemoryGuard.Candidate last = run( "last", LATE, 400, 0 );
    assertSame( last, MemoryGuard.choose( List.of( last, first ), 90, 85 ).run() );
    assertSame( last, MemoryGuard.choose( List.of( first, last ), 90, 85 ).run() );
  }

  @Test
  public void nothingIsStoppedBelowTheGuardOrWhenItIsOff() {
    List<MemoryGuard.Candidate> runs = List.of( run( "a", EARLY, 900, 0 ), run( "b", EARLY, 2000, 1024 ) );
    assertNull( MemoryGuard.choose( List.of( run( "a", EARLY, 900, 0 ) ), 84, 85 ) );
    assertNull( MemoryGuard.choose( List.of( run( "a", EARLY, 900, 0 ) ), -1, 85 ) );
    assertNull( "off", MemoryGuard.choose( runs, 99, 0 ) );
    assertNull( MemoryGuard.choose( List.of(), 99, 85 ) );
  }

  @Test
  public void theSettingIsAPercentageOrZeroForOff() {
    assertEquals( 85, MemoryGuard.percent( null, null ) );
    assertEquals( 85, MemoryGuard.percent( " ", null ) );
    assertEquals( 70, MemoryGuard.percent( "70", null ) );
    assertEquals( 0, MemoryGuard.percent( "0", null ) );
    assertEquals( 85, MemoryGuard.percent( "100", null ) );
    assertEquals( 85, MemoryGuard.percent( "lots", null ) );
    assertEquals( 512 * MB, MemoryGuard.limitBytes( "512" ) );
    assertEquals( 0, MemoryGuard.limitBytes( "0" ) );
    assertEquals( 0, MemoryGuard.limitBytes( "x" ) );
    assertEquals( 0, MemoryGuard.limitBytes( null ) );
  }

  @Test
  public void theEstimateCountsTheRowsKnownStepsKeep() {
    SortRowsData sort = new SortRowsData();
    sort.buffer = new ArrayList<>();
    for ( int i = 0; i < 1000; i++ ) {
      sort.buffer.add( new Object[] { i } );
    }
    assertEquals( 1000, MemoryEstimate.held( sort ) );
    MemoryGroupByData group = new MemoryGroupByData();
    group.map = new HashMap<>();
    assertEquals( 0, MemoryEstimate.held( group ) );
    assertEquals( "a step not known to keep rows", 0, MemoryEstimate.held( new org.pentaho.di.trans.steps.dummytrans.DummyTransData() ) );

    RowMeta meta = new RowMeta();
    ValueMetaString name = new ValueMetaString( "name" );
    name.setLength( 100 );
    meta.addValueMeta( name );
    meta.addValueMeta( new ValueMetaInteger( "id" ) );
    assertEquals( 16 + 8 * 2 + ( 40 + 100 ) + 16, MemoryEstimate.rowBytes( meta ) );
    assertEquals( MemoryEstimate.UNKNOWN_ROW_BYTES, MemoryEstimate.rowBytes( null ) );
  }

  /** A transformation that sorts rows that never end: its sort buffer grows until something stops it. */
  private static Trans sorting( String trayJobId, String limitMb, boolean endless, int rows ) throws Exception {
    RowGeneratorMeta gen = new RowGeneratorMeta();
    gen.setDefault();
    gen.allocate( 1 );
    gen.setFieldName( new String[] { "name" } );
    gen.setFieldType( new String[] { "String" } );
    gen.setValue( new String[] { "a row of some text to sort" } );
    gen.setFieldLength( new int[] { 40 } );
    gen.setFieldPrecision( new int[] { -1 } );
    gen.setRowLimit( Integer.toString( rows ) );
    gen.setNeverEnding( endless );
    gen.setIntervalInMs( "0" );
    SortRowsMeta sort = new SortRowsMeta();
    sort.setDefault();
    sort.allocate( 1 );
    sort.setFieldName( new String[] { "name" } );
    sort.setAscending( new boolean[] { true } );
    sort.setCaseSensitive( new boolean[] { true } );
    sort.setCollatorEnabled( new boolean[] { false } );
    sort.setCollatorStrength( new int[] { 0 } );
    sort.setPreSortedField( new boolean[] { false } );
    sort.setSortSize( "100000000" ); // in memory: never spills in this test
    sort.setFreeMemoryLimit( "" );
    TransMeta meta = new TransMeta();
    meta.setName( trayJobId );
    StepMeta g = new StepMeta( "Generate", gen );
    StepMeta s = new StepMeta( "Sort", sort );
    meta.addStep( g );
    meta.addStep( s );
    meta.addTransHop( new TransHopMeta( g, s ) );
    meta.setVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE, trayJobId );
    if ( limitMb != null ) {
      meta.setVariable( MemoryGuard.LIMIT_VARIABLE, limitMb );
    }
    Trans trans = new Trans( meta );
    trans.execute( null );
    return trans;
  }

  @Test
  public void aRunOverItsLimitIsStoppedAndReportsTheGuardsReasonWhileItsNeighbourFinishes() throws Exception {
    Trans hungry = sorting( "11111111-1111-1111-1111-111111111111", "1", true, 0 );
    Trans neighbour = sorting( "22222222-2222-2222-2222-222222222222", null, false, 100 );
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry h = new CarteObjectEntry( "hungry", "c-1" );
    CarteObjectEntry n = new CarteObjectEntry( "neighbour", "c-2" );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( h, n ) );
    when( transformations.getTransformation( h ) ).thenReturn( hungry );
    when( transformations.getTransformation( n ) ).thenReturn( neighbour );
    when( jobs.getJobObjects() ).thenReturn( List.of() );
    try {
      MemoryGuard.Decision d = null;
      for ( int i = 0; i < 200 && d == null; i++ ) {
        d = MemoryGuard.choose( MemoryGuard.candidates( transformations, jobs ), 10, 85 );
        if ( d == null ) {
          Thread.sleep( 50 );
        }
      }
      assertNotNull( "the sort buffer grew past 1 MB", d );
      assertSame( hungry, d.run().run() );
      assertEquals( "11111111-1111-1111-1111-111111111111", d.run().trayJobId() );
      assertTrue( d.message(), d.message().endsWith( "over its memory limit of 1 MB." ) );
      MemoryGuard.stop( d, 10, null );

      hungry.waitUntilFinished();
      neighbour.waitUntilFinished();
      List<WorkerSnapshot.Run> runs = new CarteRunSource( transformations, jobs ).currentRuns();
      WorkerSnapshot.Run stopped = runs.get( 0 );
      assertEquals( Trans.STRING_FINISHED_WITH_ERRORS, stopped.status );
      assertEquals( MemoryGuard.ERROR_CODE, stopped.errorCode );
      assertEquals( d.message(), stopped.error );
      assertEquals( MemoryGuard.ERROR_CODE, stopped.toJson().get( "errorCode" ) );
      WorkerSnapshot.Run other = runs.get( 1 );
      assertEquals( "the neighbour went on", Trans.STRING_FINISHED, other.status );
      assertNull( other.errorCode );
      assertNull( other.toJson().get( "errorCode" ) );
      assertTrue( "a stopped run isn't a candidate again",
        MemoryGuard.candidates( transformations, jobs ).isEmpty() );
    } finally {
      hungry.stopAll();
      neighbour.stopAll();
    }
  }

  /**
   * CWDI-449: several runs over their own limits are all stopped at once. Waiting between such stops let runs that grew
   * together run a worker out of memory; the pause is only for stops that protect the worker.
   */
  @Test
  public void everyRunOverItsOwnLimitIsStoppedWithoutWaiting() throws Exception {
    Trans first = sorting( "33333333-3333-3333-3333-333333333333", "1", true, 0 );
    Trans second = sorting( "44444444-4444-4444-4444-444444444444", "1", true, 0 );
    TransformationMap transformations = mock( TransformationMap.class );
    JobMap jobs = mock( JobMap.class );
    CarteObjectEntry a = new CarteObjectEntry( "first", "c-3" );
    CarteObjectEntry b = new CarteObjectEntry( "second", "c-4" );
    when( transformations.getTransformationObjects() ).thenReturn( List.of( a, b ) );
    when( transformations.getTransformation( a ) ).thenReturn( first );
    when( transformations.getTransformation( b ) ).thenReturn( second );
    when( jobs.getJobObjects() ).thenReturn( List.of() );
    org.pentaho.di.core.logging.LogChannelInterface log = mock( org.pentaho.di.core.logging.LogChannelInterface.class );
    try {
      for ( int i = 0; i < 200 && MemoryGuard.candidates( transformations, jobs ).stream()
        .anyMatch( c -> c.overBy() <= 0 ); i++ ) {
        Thread.sleep( 50 );
      }
      MemoryGuard.resetPause();
      MemoryGuard.look( log, 85, transformations, jobs );
      MemoryGuard.look( log, 85, transformations, jobs ); // a moment later, well within the pause
      assertNotNull( MemoryGuard.stoppedWhy( first ) );
      assertNotNull( "both were over their limits", MemoryGuard.stoppedWhy( second ) );
    } finally {
      first.stopAll();
      second.stopAll();
      MemoryGuard.resetPause();
    }
  }

  /** CWDI-449: stopping to protect the worker still waits between stops, and never in a pass that stopped over-limit runs. */
  @Test
  public void stopsToProtectTheWorkerStillWaitBetweenThemselves() {
    MemoryGuard.Candidate big = run( "big", EARLY, 400, 0 );
    MemoryGuard.Candidate small = run( "small", LATE, 100, 0 );
    assertEquals( 1, MemoryGuard.decide( List.of( big, small ), 95, 85, true ).size() );
    assertSame( big, MemoryGuard.decide( List.of( big, small ), 95, 85, true ).get( 0 ).run() );
    assertTrue( "within the pause", MemoryGuard.decide( List.of( big, small ), 95, 85, false ).isEmpty() );
    MemoryGuard.Candidate over1 = run( "over1", EARLY, 300, 200 );
    MemoryGuard.Candidate over2 = run( "over2", LATE, 250, 100 );
    List<MemoryGuard.Decision> both = MemoryGuard.decide( List.of( big, over1, over2 ), 95, 85, false );
    assertEquals( "over-limit runs aren't held by the pause, and the largest isn't added", 2, both.size() );
    assertSame( "most over first", over2, both.get( 0 ).run() );
    assertSame( over1, both.get( 1 ).run() );
  }

  @Test
  public void aJobCountsTheTransformationsItRunsNow() {
    Job job = mock( Job.class );
    when( job.getActiveJobEntryTransformations() ).thenReturn( java.util.Map.of() );
    when( job.getActiveJobEntryJobs() ).thenReturn( java.util.Map.of() );
    assertEquals( 0, MemoryEstimate.of( job ) );
  }

  @Test
  public void theRunRequestCarriesTheLimit() throws Exception {
    com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
    String base = "{\"trayJobId\":\"11111111-1111-1111-1111-111111111111\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"file\",\"path\":\"/etl/a.ktr\"}";
    assertEquals( 0, TrayRunRequest.parse( json.readTree( base + "}" ) ).memoryLimitMb );
    assertEquals( 512, TrayRunRequest.parse( json.readTree( base + ",\"memoryLimitMb\":512}" ) ).memoryLimitMb );
    assertFalse( "CWDI-651", TrayRunRequest.parse( json.readTree( base + "}" ) ).keepLog );
    assertTrue( TrayRunRequest.parse( json.readTree( base + ",\"keepLog\":true}" ) ).keepLog );
    try {
      TrayRunRequest.parse( json.readTree( base + ",\"memoryLimitMb\":-1}" ) );
      throw new AssertionError( "a negative limit is refused" );
    } catch ( IllegalArgumentException e ) {
      assertTrue( e.getMessage().contains( "memoryLimitMb" ) );
    }
  }

  /** CWDI-445: new runs are refused only while the heap is at the guard and runs are going. */
  @Test
  public void newRunsAreRefusedOnlyWhileTheHeapIsAtTheGuardWithRunsGoing() {
    assertEquals( "this worker's memory is 90% full after garbage collection (its guard is at 85%); it takes no new "
      + "runs until it is below", MemoryGuard.refusal( 90, 85, 2 ) );
    assertNotNull( MemoryGuard.refusal( 85, 85, 1 ) );
    assertNull( "below the guard", MemoryGuard.refusal( 84, 85, 2 ) );
    // Nothing runs: the reading may be from before the last runs ended, and with nothing allocating no collection
    // comes to update it. Refusing then would refuse for ever.
    assertNull( "no runs going", MemoryGuard.refusal( 95, 85, 0 ) );
    assertNull( "guard off", MemoryGuard.refusal( 95, 0, 2 ) );
    assertNull( "heap unknown", MemoryGuard.refusal( -1, 85, 2 ) );
  }

  // ---- CWDI-450: a run is admitted only if its limit fits the memory budget the runs going leave.

  private static final long BUDGET = 653 * MB; // 85% of a 768 MB heap
  private static final long SHARE = 109 * MB;  // the budget over 6 slots

  @Test
  public void aRunIsAdmittedOnlyIfItsLimitFitsTheBudgetLeft() {
    MemoryGuard.resetReservations();
    List<MemoryGuard.Candidate> four = List.of( run( "a", EARLY, 10, 150 ), run( "b", EARLY, 10, 150 ),
      run( "c", EARLY, 10, 150 ), run( "d", LATE, 10, 150 ) );
    assertNull( "300 + 150 fits", MemoryGuard.admit( "new-1", 150 * MB, four.subList( 0, 2 ), BUDGET, SHARE, 0 ) );
    MemoryGuard.resetReservations();
    assertEquals( "this worker's runs have 600 MB of its 653 MB memory budget, and this run needs 150 MB; it takes "
      + "the run once enough of them have ended", MemoryGuard.admit( "new-2", 150 * MB, four, BUDGET, SHARE, 0 ) );
    assertNull( "53 MB still fit", MemoryGuard.admit( "new-3", 53 * MB, four, BUDGET, SHARE, 0 ) );
  }

  @Test
  public void aRunCountsAtItsLimitOrItsShareOrWhatItHoldsIfThatIsMore() {
    MemoryGuard.resetReservations();
    // No limit: its share (109). Over its limit: what it holds (400, not 150).
    List<MemoryGuard.Candidate> going = List.of( run( "free", EARLY, 10, 0 ), run( "over", EARLY, 400, 150 ) );
    assertNull( "509 + 109 fits", MemoryGuard.admit( "x", SHARE, going, BUDGET, SHARE, 0 ) );
    MemoryGuard.resetReservations();
    assertNotNull( "509 + 150 doesn't", MemoryGuard.admit( "y", 150 * MB, going, BUDGET, SHARE, 0 ) );
  }

  @Test
  public void aWorkerWithNothingGoingTakesAnyRun() {
    MemoryGuard.resetReservations();
    assertNull( "it runs alone, held to its limit, rather than waiting for ever",
      MemoryGuard.admit( "big", 2048 * MB, List.of(), BUDGET, SHARE, 0 ) );
  }

  @Test
  public void runsAdmittedButNotYetGoingCountUntilTheyAreOrForAMinute() {
    MemoryGuard.resetReservations();
    // Tray sends several runs at once: each must count before its steps are running.
    assertNull( MemoryGuard.admit( "r1", 300 * MB, List.of(), BUDGET, SHARE, 0 ) );
    assertNull( MemoryGuard.admit( "r2", 300 * MB, List.of(), BUDGET, SHARE, 1_000 ) );
    assertNotNull( "600 + 300 is over", MemoryGuard.admit( "r3", 300 * MB, List.of(), BUDGET, SHARE, 2_000 ) );
    // r1 is going now: counted once, as itself.
    List<MemoryGuard.Candidate> going = List.of( run( "r1", EARLY, 10, 300 ) );
    assertNotNull( MemoryGuard.admit( "r3", 300 * MB, going, BUDGET, SHARE, 3_000 ) );
    assertNull( "r2's reservation lapsed after a minute", MemoryGuard.admit( "r3", 300 * MB, going, BUDGET, SHARE, 62_000 ) );
    MemoryGuard.resetReservations();
  }

  /** CWDI-529: a 1-slot worker takes the next run as soon as the last one has ended, not a minute later. */
  @Test
  public void aRunThatEndedBeforeItWasSeenGoingNoLongerCounts() {
    MemoryGuard.resetReservations();
    long budget = 841 * MB;
    // 1 slot: the run without a limit needs the whole budget
    assertNull( MemoryGuard.admit( "short-1", budget, List.of(), java.util.Set.of(), 0, budget, budget, 0 ) );
    // it ran for 2 s and ended between two admissions: never seen going
    assertNotNull( "still counted while it may not have started",
      MemoryGuard.admit( "short-2", budget, List.of(), java.util.Set.of(), 0, budget, budget, 1_000 ) );
    assertNull( "taken at once once short-1 has ended",
      MemoryGuard.admit( "short-2", budget, List.of(), java.util.Set.of( "short-1" ), 0, budget, budget, 3_000 ) );
    MemoryGuard.resetReservations();
  }

  @Test
  public void finishedRunsInCarteAreTheEndedOnes() {
    TransformationMap transformations = new TransformationMap();
    JobMap jobs = new JobMap();
    Trans done = mock( Trans.class );
    when( done.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ) ).thenReturn( "t-done" );
    when( done.isFinished() ).thenReturn( true );
    Trans going = mock( Trans.class );
    when( going.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ) ).thenReturn( "t-going" );
    Trans notTray = mock( Trans.class );
    when( notTray.isFinished() ).thenReturn( true );
    Job jobDone = mock( Job.class );
    when( jobDone.getVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE ) ).thenReturn( "j-done" );
    when( jobDone.isFinished() ).thenReturn( true );
    transformations.addTransformation( "a", "1", done, null );
    transformations.addTransformation( "b", "2", going, null );
    transformations.addTransformation( "c", "3", notTray, null );
    jobs.addJob( "d", "4", jobDone, null );
    assertEquals( java.util.Set.of( "t-done", "j-done" ), MemoryGuard.ended( transformations, jobs ) );
  }

  @Test
  public void theSettingsAreReadSafely() {
    assertEquals( 1_000, MemoryGuard.period( null ) );
    assertEquals( 2_000, MemoryGuard.period( "2000" ) );
    assertEquals( "at least 250 ms", 250, MemoryGuard.period( "10" ) );
    assertEquals( 1_000, MemoryGuard.period( "soon" ) );
    assertEquals( 0, MemoryGuard.limitBytes( null ) );
    assertEquals( 200 * MB, MemoryGuard.limitBytes( "200" ) );
    assertEquals( 200 * MB, MemoryGuard.limitOr( 0, 200 * MB ) );
    assertEquals( 150 * MB, MemoryGuard.limitOr( 150 * MB, 200 * MB ) );
  }

  // ---- CWDI-450: under pressure, runs without a limit are held to their share.

  @Test
  public void underPressureEveryRunWithoutALimitOverItsShareIsStoppedMostOverFirst() {
    List<MemoryGuard.Candidate> runs = List.of( run( "small", EARLY, 50, 0 ), run( "big", EARLY, 300, 0 ),
      run( "bigger", LATE, 320, 0 ), run( "limited", EARLY, 200, 400 ) );
    List<MemoryGuard.Decision> d = MemoryGuard.decide( runs, 88, 85, SHARE, false );
    assertEquals( List.of( "bigger", "big" ), d.stream().map( x -> x.run().trayJobId() ).toList() );
    assertEquals( MemoryGuard.SHARE_CODE, d.get( 0 ).code() );
    assertEquals( "The run was stopped: the worker was nearly out of memory (88% full after garbage collection) and "
      + "this run, which has no memory limit, held about 320 MB, more than its share of 109 MB. Set a memory limit on "
      + "the pipeline, or run it when the worker is less busy.", d.get( 0 ).message() );
    assertFalse( "over-share stops don't start the pause", d.get( 0 ).protects() );
    assertTrue( "no pressure, no share", MemoryGuard.decide( runs, 80, 85, SHARE, true ).isEmpty() );
  }

  @Test
  public void overLimitAndOverShareRunsAreStoppedInTheSameCheck() {
    List<MemoryGuard.Candidate> runs = List.of( run( "free", EARLY, 300, 0 ), run( "capped", EARLY, 200, 150 ),
      run( "fine", EARLY, 20, 0 ) );
    List<MemoryGuard.Decision> d = MemoryGuard.decide( runs, 90, 85, SHARE, false );
    assertEquals( List.of( "capped", "free" ), d.stream().map( x -> x.run().trayJobId() ).toList() );
    assertEquals( MemoryGuard.ERROR_CODE, d.get( 0 ).code() );
    assertEquals( MemoryGuard.SHARE_CODE, d.get( 1 ).code() );
  }

  @Test
  public void theLastRunGoingIsNeverStoppedForItsShare() {
    // Alone: only the protect stop applies, with its own code and pause.
    List<MemoryGuard.Decision> alone = MemoryGuard.decide( List.of( run( "solo", EARLY, 600, 0 ) ), 90, 85, SHARE, true );
    assertEquals( 1, alone.size() );
    assertEquals( MemoryGuard.ERROR_CODE, alone.get( 0 ).code() );
    assertTrue( alone.get( 0 ).protects() );
    assertTrue( MemoryGuard.decide( List.of( run( "solo", EARLY, 600, 0 ) ), 90, 85, SHARE, false ).isEmpty() );
    // Two over their share: the one most over goes, the other keeps going.
    List<MemoryGuard.Decision> two = MemoryGuard.decide( List.of( run( "a", EARLY, 300, 0 ), run( "b", EARLY, 250, 0 ) ),
      90, 85, SHARE, true );
    assertEquals( List.of( "a" ), two.stream().map( x -> x.run().trayJobId() ).toList() );
    // A run over its limit is stopped and leaves one: that one isn't stopped for its share.
    List<MemoryGuard.Decision> after = MemoryGuard.decide( List.of( run( "capped", EARLY, 200, 150 ),
      run( "b", EARLY, 250, 0 ) ), 90, 85, SHARE, true );
    assertEquals( List.of( "capped" ), after.stream().map( x -> x.run().trayJobId() ).toList() );
  }

  // ---- CWDI-452: runs the guard stopped hold their memory until they unwind.

  @Test
  public void aProtectStopIsNeverOfARunHoldingAlmostNothing() {
    // The heap is full but the largest run left holds 1 MB: the memory is elsewhere, stopping it frees nothing.
    List<MemoryGuard.Candidate> light = List.of( run( "light", EARLY, 1, 0 ), run( "lighter", LATE, 0, 0 ) );
    assertTrue( MemoryGuard.decide( light, 92, 85, SHARE, BUDGET / 20, true ).isEmpty() );
    List<MemoryGuard.Candidate> heavy = List.of( run( "light", EARLY, 1, 0 ), run( "heavy", LATE, 40, 0 ) );
    assertEquals( "heavy", MemoryGuard.decide( heavy, 92, 85, SHARE, BUDGET / 20, true ).get( 0 ).run().trayJobId() );
  }

  @Test
  public void noProtectStopWhileStoppedRunsUnwindUnlessTheHeapStaysOver95() {
    assertTrue( MemoryGuard.protectAllowed( 20_000, 0, false, 0 ) );
    assertFalse( "within the pause", MemoryGuard.protectAllowed( 5_000, 0, false, 5 ) );
    assertFalse( "runs are unwinding", MemoryGuard.protectAllowed( 20_000, 0, true, 0 ) );
    assertFalse( MemoryGuard.protectAllowed( 20_000, 0, true, 2 ) );
    assertTrue( "over 95% for 3 checks: the unwind may be stuck", MemoryGuard.protectAllowed( 20_000, 0, true, 3 ) );
  }

  @Test
  public void stoppedRunsCountUntilTheyEndOrForAMinute() {
    MemoryGuard.resetPause();
    java.util.function.Predicate<Object> before = MemoryGuard.stillGoing;
    java.util.Set<Object> going = new java.util.HashSet<>();
    MemoryGuard.stillGoing = going::contains;
    try {
      Object a = new Object();
      Object b = new Object();
      going.add( a );
      going.add( b );
      MemoryGuard.unwinding( a, 300 * MB, 1_000 );
      MemoryGuard.unwinding( b, 200 * MB, 30_000 );
      assertEquals( 500 * MB, MemoryGuard.unwinding( 31_000 )[ 0 ] );
      assertEquals( 2, MemoryGuard.unwinding( 31_000 )[ 1 ] );
      going.remove( b );
      assertEquals( "b ended", 300 * MB, MemoryGuard.unwinding( 31_000 )[ 0 ] );
      assertEquals( "a was stopped over a minute ago", 0, MemoryGuard.unwinding( 61_000 )[ 1 ] );

      // In admission they count as taken, and the worker isn't idle while they unwind.
      MemoryGuard.resetReservations();
      assertNotNull( MemoryGuard.admit( "n1", 400 * MB, List.of(), 300 * MB, BUDGET, SHARE, 31_000 ) );
      assertNull( MemoryGuard.admit( "n2", 300 * MB, List.of(), 300 * MB, BUDGET, SHARE, 31_000 ) );
      MemoryGuard.resetReservations();
    } finally {
      MemoryGuard.stillGoing = before;
      MemoryGuard.resetPause();
    }
  }

  // ---- CWDI-453: runs without a limit start a little apart, so each shows its size before the next.

  @Test
  public void runsWithoutALimitStartAtMostOnePerCheckWhileAnotherIsYoung() {
    MemoryGuard.resetRamp();
    try {
      assertEquals( "the first starts now", 0, MemoryGuard.rampWait( 10_000, 3_000, 1_000 ) );
      MemoryGuard.rampStarted( 10_000 );
      assertEquals( "the next waits for the guard's next look", 1_000, MemoryGuard.rampWait( 10_000, 3_000, 1_000 ) );
      assertEquals( 400, MemoryGuard.rampWait( 10_600, 3_000, 1_000 ) );
      assertEquals( 0, MemoryGuard.rampWait( 11_000, 3_000, 1_000 ) );
      MemoryGuard.rampStarted( 11_000 );
      MemoryGuard.rampStarted( 12_000 );
      assertEquals( 1_000, MemoryGuard.rampWait( 12_000, 3_000, 1_000 ) );
      assertEquals( "all three are over 3 s old: no wait", 0, MemoryGuard.rampWait( 15_000, 3_000, 1_000 ) );
      MemoryGuard.rampStarted( 20_000 );
      assertEquals( "0 turns the ramp off", 0, MemoryGuard.rampWait( 20_000, 0, 1_000 ) );
    } finally {
      MemoryGuard.resetRamp();
    }
  }

  @Test
  public void theRampSettingIsReadSafely() {
    assertEquals( 3_000, MemoryGuard.ramp( null ) );
    assertEquals( 5_000, MemoryGuard.ramp( "5000" ) );
    assertEquals( 0, MemoryGuard.ramp( "0" ) );
    assertEquals( 0, MemoryGuard.ramp( "-4" ) );
    assertEquals( 3_000, MemoryGuard.ramp( "soon" ) );
  }

  // ---- CWDI-456: a budget refusal asks Tray to try again in about two checks, not 15 s.

  @Test
  public void aBudgetRefusalAsksAgainInAboutTwoChecksWithJitter() {
    assertEquals( "1 s checks, no jitter: 2 s", 2, MemoryGuard.budgetRetry( 1_000, 0.5, 0.0 ) );
    // 1.6 s: down to 1 or up to 2, in proportion
    assertEquals( 1, MemoryGuard.budgetRetry( 1_000, 0.0, 0.7 ) );
    assertEquals( 2, MemoryGuard.budgetRetry( 1_000, 0.0, 0.5 ) );
    // 2.4 s: 2 or 3
    assertEquals( 3, MemoryGuard.budgetRetry( 1_000, 0.9999, 0.1 ) );
    assertEquals( 2, MemoryGuard.budgetRetry( 1_000, 0.9999, 0.9 ) );
    assertEquals( "never under 1 s", 1, MemoryGuard.budgetRetry( 250, 0.0, 0.9 ) );
    assertEquals( "never over 30 s", 30, MemoryGuard.budgetRetry( 60_000, 0.5, 0.0 ) );
    // Over many refusals the retries spread from 1 to 3 s, averaging about 2.
    java.util.Random r = new java.util.Random( 456 );
    int[] seen = new int[ 4 ];
    double sum = 0;
    for ( int i = 0; i < 10_000; i++ ) {
      int s = MemoryGuard.budgetRetry( 1_000, r.nextDouble(), r.nextDouble() );
      seen[ s ]++;
      sum += s;
    }
    assertTrue( seen[ 1 ] > 0 && seen[ 2 ] > 0 && seen[ 3 ] > 0 );
    assertEquals( 2.0, sum / 10_000, 0.05 );
  }

  // ---- CWDI-454: a need Tray learned from the pipeline's earlier runs.

  private static MemoryGuard.Candidate needing( String id, long estimateMb, long needMb ) {
    return new MemoryGuard.Candidate( new Object(), id, EARLY, estimateMb * MB, 0, 0, needMb * MB );
  }

  @Test
  public void theRunRequestCarriesTheNeed() throws Exception {
    com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
    String base = "{\"trayJobId\":\"11111111-1111-1111-1111-111111111111\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"file\",\"path\":\"/etl/a.ktr\"}";
    assertEquals( 0, TrayRunRequest.parse( json.readTree( base + "}" ) ).memoryNeedMb );
    assertEquals( 150, TrayRunRequest.parse( json.readTree( base + ",\"memoryNeedMb\":150}" ) ).memoryNeedMb );
    try {
      TrayRunRequest.parse( json.readTree( base + ",\"memoryNeedMb\":1.5}" ) );
      throw new AssertionError( "a need that isn't a whole number is refused" );
    } catch ( IllegalArgumentException e ) {
      assertTrue( e.getMessage().contains( "memoryNeedMb" ) );
    }
  }

  @Test
  public void aRunIsAdmittedByItsLimitElseItsNeedElseItsShare() throws Exception {
    TrayRunRequest r = TrayRunRequest.parse( new com.fasterxml.jackson.databind.ObjectMapper().readTree(
      "{\"trayJobId\":\"11111111-1111-1111-1111-111111111111\",\"kind\":\"trans\","
        + "\"source\":{\"type\":\"file\",\"path\":\"/etl/a.ktr\"}}" ) );
    assertEquals( "no limit, no need: its share", SHARE, MemoryGuard.need( r, 0, SHARE ) );
    assertTrue( MemoryGuard.sizeUnknown( r, 0 ) );
    r.memoryNeedMb = 40;
    assertEquals( "its learned need, below its share", 40 * MB, MemoryGuard.need( r, 0, SHARE ) );
    assertFalse( "its size is known: not held back by the ramp", MemoryGuard.sizeUnknown( r, 0 ) );
    r.memoryNeedMb = 300;
    assertEquals( "or above it", 300 * MB, MemoryGuard.need( r, 0, SHARE ) );
    assertEquals( "the worker's default limit wins", 200 * MB, MemoryGuard.need( r, 200 * MB, SHARE ) );
    r.memoryLimitMb = 100;
    assertEquals( "and its own limit before that", 100 * MB, MemoryGuard.need( r, 200 * MB, SHARE ) );
  }

  @Test
  public void aRunGoingCountsAtItsNeedInsteadOfItsShare() {
    MemoryGuard.resetReservations();
    // 5 light runs that need 40 MB each: 200 MB, where at their share they would count 545 MB
    List<MemoryGuard.Candidate> light = new ArrayList<>();
    for ( int i = 0; i < 5; i++ ) {
      light.add( needing( "l" + i, 10, 40 ) );
    }
    assertNull( "200 + 150 fits", MemoryGuard.admit( "x", 150 * MB, light, BUDGET, SHARE, 0 ) );
    MemoryGuard.resetReservations();
    // a run holding more than its need counts at what it holds
    List<MemoryGuard.Candidate> grown = List.of( needing( "g", 500, 40 ) );
    assertNotNull( "500 + 160 doesn't", MemoryGuard.admit( "y", 160 * MB, grown, BUDGET, SHARE, 0 ) );
    MemoryGuard.resetReservations();
  }

  @Test
  public void aRunWithANeedIsStoppedForItsShareOnlyOverItsNeed() {
    // heap at the guard; both hold more than their share (109 MB), but the first learned it needs 300 MB
    MemoryGuard.Candidate heavy = needing( "heavy", 250, 300 );
    MemoryGuard.Candidate other = needing( "other", 200, 0 );
    List<MemoryGuard.Decision> d = MemoryGuard.decide( List.of( heavy, other ), 90, 85, SHARE, false );
    assertEquals( 1, d.size() );
    assertSame( other, d.get( 0 ).run() );
    MemoryGuard.Candidate grew = needing( "grew", 350, 300 );
    d = MemoryGuard.decide( List.of( grew, other ), 90, 85, SHARE, false );
    assertEquals( "one stop: the last run going is never stopped for its share", 1, d.size() );
    assertSame( grew, d.get( 0 ).run() );
    assertTrue( d.get( 0 ).message(), d.get( 0 ).message().contains( "more than the 300 MB its earlier runs needed" ) );
    assertEquals( "a need is never a limit", Long.MIN_VALUE, grew.overBy() );
  }

  @Test
  public void theGuardKeepsEachRunsPeak() {
    Object run = new Object();
    Instant began = Instant.parse( "2026-12-22T10:00:00Z" );
    MemoryGuard.Candidate c = new MemoryGuard.Candidate( run, "p", began, 10 * MB, 0 );
    MemoryGuard.notePeaks( List.of( c ) );
    MemoryGuard.notePeaks( List.of( new MemoryGuard.Candidate( run, "p", began, 90 * MB, 0 ) ) );
    MemoryGuard.notePeaks( List.of( new MemoryGuard.Candidate( run, "p", began, 30 * MB, 0 ) ) );
    assertEquals( 90 * MB, MemoryGuard.peak( run, began ) );
    assertEquals( "started again: the earlier run's peak isn't its", -1, MemoryGuard.peak( run, began.plusSeconds( 60 ) ) );
    assertEquals( -1, MemoryGuard.peak( new Object(), began ) );
  }
}
