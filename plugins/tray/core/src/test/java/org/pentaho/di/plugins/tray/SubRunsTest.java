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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.NotePadMeta;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobListener;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.job.entry.JobEntryCopy;
import org.pentaho.di.job.entry.JobEntryInterface;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;

/** What is kept of sub-runs (CWDI-247), and when it goes. {@link RunDetailsCarteTest} has the real thing. */
public class SubRunsTest {

  private final SubRuns subRuns = new SubRuns( 7 ); // two transformations of two steps, not three

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  private Job job( String runId, List<JobListener> listeners ) throws Exception {
    Job job = mock( Job.class );
    when( job.getContainerObjectId() ).thenReturn( runId );
    when( job.getJobMeta() ).thenReturn( new JobMeta() );
    when( job.getJobEntryListeners() ).thenReturn( new ArrayList<>() );
    doAnswer( i -> listeners.add( i.getArgument( 0 ) ) ).when( job ).addJobListener( any() );
    return job;
  }

  private Job started( String runId ) throws Exception {
    Job job = job( runId, new ArrayList<>() );
    subRuns.follow( job, id -> job );
    return job;
  }

  private static JobEntryCopy entry( String name, int copy ) {
    JobEntryCopy c = mock( JobEntryCopy.class );
    when( c.getName() ).thenReturn( name );
    when( c.getNr() ).thenReturn( copy );
    return c;
  }

  /** An entry that runs a transformation of two steps; none when it runs elsewhere. */
  private static JobEntryTrans two( boolean here ) {
    TransMeta meta = new TransMeta();
    meta.addStep( new StepMeta( "a", null ) );
    meta.addStep( new StepMeta( "b", null ) );
    Trans trans = mock( Trans.class );
    when( trans.getTransMeta() ).thenReturn( meta );
    when( trans.isFinishedOrStopped() ).thenReturn( true );
    JobEntryTrans e = mock( JobEntryTrans.class );
    when( e.getTrans() ).thenReturn( here ? trans : null );
    return e;
  }

  private void run( Job job, JobEntryCopy entry, JobEntryTrans what ) {
    subRuns.beforeExecution( job, entry, what );
    subRuns.afterExecution( job, entry, what, new Result() );
  }

  private Map<String, Object> at( String runId, String name, int copy ) {
    return subRuns.read( runId, List.of( new SubRuns.Part( name, copy ) ) );
  }

  @Test
  public void theLimitIsForAllRunsTogetherAndTheOldestGoFirst() throws Exception {
    Job one = started( "one" );
    Job two = started( "two" );
    run( one, entry( "x", 0 ), two( true ) );
    run( two, entry( "x", 0 ), two( true ) );
    assertNotNull( at( "one", "x", 0 ) );
    run( two, entry( "x", 1 ), two( true ) );
    assertNull( at( "one", "x", 0 ) );
    assertNotNull( at( "two", "x", 0 ) );
    assertNotNull( at( "two", "x", 1 ) );
  }

  @Test
  public void notesAndEmptyTransformationsCountTowardsTheLimitToo() throws Exception {
    Job job = started( "one" );
    run( job, entry( "x", 0 ), two( true ) );
    JobEntryTrans wordy = two( true );
    wordy.getTrans().getTransMeta().addNote( new NotePadMeta( "n".repeat( 1000 ), 0, 0, 10, 10 ) );
    run( job, entry( "wordy", 0 ), wordy );
    assertNull( at( "one", "x", 0 ) );
    assertNotNull( at( "one", "wordy", 0 ) );

    Job other = started( "two" );
    for ( int i = 0; i < 20; i++ ) {
      JobEntryTrans empty = mock( JobEntryTrans.class );
      Trans trans = mock( Trans.class );
      when( trans.getTransMeta() ).thenReturn( new TransMeta() );
      when( empty.getTrans() ).thenReturn( trans );
      run( other, entry( "e", i ), empty );
    }
    assertEquals( "two jobs and what the limit leaves", 2 + 7, subRuns.size() );
  }

  @Test
  public void anEntryWhoseNameIsCutCannotBeOpened() throws Exception {
    Job job = started( "one" );
    run( job, entry( "n".repeat( 200 ), 0 ), two( true ) );
    run( job, entry( "n".repeat( 201 ), 1 ), two( true ) );
    List<?> rows = (List<?>) subRuns.read( "one", List.of() ).get( "entries" );
    assertEquals( true, ( (Map<?, ?>) rows.get( 0 ) ).get( "opens" ) );
    assertEquals( false, ( (Map<?, ?>) rows.get( 1 ) ).get( "opens" ) );
    assertEquals( "finished", ( (Map<?, ?>) rows.get( 1 ) ).get( "state" ) );
    assertEquals( 2, subRuns.size() );
  }

  @Test
  public void anEntryInALoopIsKeptOnceAndShowsItsLatestExecution() throws Exception {
    Job job = started( "one" );
    for ( int i = 0; i < 50; i++ ) {
      run( job, entry( "x", 0 ), two( true ) );
    }
    run( job, entry( "y", 0 ), two( true ) );
    assertEquals( 50, ( (Map<?, ?>) at( "one", "x", 0 ).get( "execution" ) ).get( "number" ) );
    assertEquals( 3, subRuns.size() );
  }

  @Test
  public void everythingGoesWhenCarteDropsAnEndedRun() throws Exception {
    List<JobListener> listeners = new ArrayList<>();
    Job job = job( "one", listeners );
    subRuns.follow( job, id -> job );
    run( job, entry( "x", 0 ), two( true ) );
    subRuns.retain( Set.of() );
    assertNotNull( "still running, so it may be newer than the list", at( "one", "x", 0 ) );
    for ( JobListener l : listeners ) {
      l.jobFinished( job );
    }
    subRuns.retain( Set.of( "one" ) );
    assertNotNull( at( "one", "x", 0 ) );
    subRuns.retain( Set.of( "two" ) );
    assertEquals( 0, subRuns.size() );
  }

  @Test
  public void anEntryThatRanElsewhereCannotBeOpened() throws Exception {
    Job job = started( "one" );
    run( job, entry( "x", 0 ), two( false ) );
    assertNull( at( "one", "x", 0 ) );
    Map<?, ?> row = (Map<?, ?>) ( (List<?>) subRuns.read( "one", List.of() ).get( "entries" ) ).get( 0 );
    assertEquals( "finished", row.get( "state" ) );
    assertEquals( false, row.get( "opens" ) );
  }

  @Test
  public void anEntryWhoseTransformationWasStoppedIsStopped() throws Exception {
    Job job = started( "one" );
    JobEntryTrans what = two( true );
    when( what.getTrans().isStopped() ).thenReturn( true );
    run( job, entry( "x", 0 ), what );
    Map<?, ?> row = (Map<?, ?>) ( (List<?>) subRuns.read( "one", List.of() ).get( "entries" ) ).get( 0 );
    assertEquals( "stopped", row.get( "state" ) );
    assertEquals( "stopped", at( "one", "x", 0 ).get( "state" ) );
  }

  /** For any entry, a shell script or a wait too. The same file is in pentaho-platform's tests: change them together. */
  @Test
  @SuppressWarnings( "unchecked" )
  public void theEntriesOfAStoppedJobAreCalledWhatTheSharedExampleSays() throws Exception {
    JsonNode example = new ObjectMapper().readTree( getClass().getResource( "/subruns/stopped-job.json" ) );
    assertEquals( 4, example.get( "cases" ).size() );
    for ( JsonNode one : example.get( "cases" ) ) {
      String id = one.get( "name" ).asText();
      List<JobListener> listeners = new ArrayList<>();
      Job job = job( id, listeners );
      subRuns.follow( job, x -> job );
      JobEntryInterface shell = mock( JobEntryInterface.class );
      for ( JsonNode event : one.get( "events" ) ) {
        JobEntryCopy entry = entry( event.get( 0 ).asText(), 0 );
        String what = event.get( 1 ).asText();
        Result result = new Result();
        result.setResult( "ok".equals( what ) );
        result.setNrErrors( "ok".equals( what ) ? 0 : 1 );
        if ( "start".equals( what ) ) {
          subRuns.beforeExecution( job, entry, shell );
        } else {
          subRuns.afterExecution( job, entry, shell, result );
        }
      }
      when( job.isStopped() ).thenReturn( one.get( "stopped" ).asBoolean() );
      for ( JobListener l : listeners ) {
        l.jobFinished( job );
      }
      List<String> expected = new ArrayList<>();
      one.get( "entries" ).forEach( e -> expected.add( e.asText() ) );
      List<String> entries = new ArrayList<>();
      for ( Map<String, Object> e : (List<Map<String, Object>>) subRuns.read( id, List.of() ).get( "entries" ) ) {
        entries.add( e.get( "name" ) + " " + e.get( "state" ) + " " + ( e.containsKey( "result" ) ? e.get( "result" ) : "-" ) );
      }
      assertEquals( id, expected, entries );
    }
  }

  @Test
  public void aSubTransformationThatCouldNotStartHasFailed() throws Exception {
    Job job = started( "one" );
    JobEntryTrans what = two( true );
    Trans trans = what.getTrans();
    when( trans.isFinishedOrStopped() ).thenReturn( false );
    Result result = new Result();
    result.setNrErrors( 1 );
    subRuns.beforeExecution( job, entry( "x", 0 ), what );
    assertEquals( "waiting", at( "one", "x", 0 ).get( "state" ) );
    subRuns.afterExecution( job, entry( "x", 0 ), what, result );
    assertEquals( "failed", at( "one", "x", 0 ).get( "state" ) );
  }

  @Test
  public void aJobCarteDoesNotHoldIsLeftAlone() throws Exception {
    Job held = started( "one" );
    run( held, entry( "x", 0 ), two( true ) );
    // As the Job executor step runs one: with the id of the run it is in.
    Job inAStep = job( "one", new ArrayList<>() );
    subRuns.follow( inAStep, id -> held );
    run( inAStep, entry( "z", 0 ), two( true ) );
    assertNotNull( at( "one", "x", 0 ) );
    assertNull( at( "one", "z", 0 ) );
  }
}
