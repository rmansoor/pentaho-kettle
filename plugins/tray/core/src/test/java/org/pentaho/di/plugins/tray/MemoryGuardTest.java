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
}
