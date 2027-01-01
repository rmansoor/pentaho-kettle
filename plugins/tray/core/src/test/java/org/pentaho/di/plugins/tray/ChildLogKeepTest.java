/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobHopMeta;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.job.entry.JobEntryCopy;

/** CWDI-655: a job entry's child lines leave the buffer, and the run's log file still has them, in order. */
public class ChildLogKeepTest {

  private static final int ENTRIES = 20;
  private static final int LINES = 30;

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private final AtomicLong clock = new AtomicLong( 1_000_000 );

  @BeforeClass
  public static void kettle() throws Exception {
    KettleEnvironment.init( false );
  }

  @Before
  public void on() {
    System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
    KettleLogStore.getAppender().clear();
  }

  private EndedRuns store;

  @After
  public void off() {
    System.clearProperty( Const.KETTLE_DISCARD_CHILD_LOG );
    Job.setChildLogKeeper( null );
    if ( store != null ) {
      store.spill.untap();
    }
    EndedRuns.use( null );
    KettleLogStore.init();
  }

  /** A Transformation entry that runs a "transformation" with one step, both writing lines, without a file. */
  public static class Child extends JobEntryTrans {
    public Child( String name ) {
      super( name );
    }

    @Override
    public Result execute( Result previousResult, int nr ) {
      LoggingRegistry registry = LoggingRegistry.getInstance();
      LogChannel trans = new LogChannel( new SimpleLoggingObject( "child trans", LoggingObjectType.TRANS, this ) );
      LoggingObjectInterface transObject = registry.getLoggingObject( trans.getLogChannelId() );
      LogChannel step = new LogChannel( new SimpleLoggingObject( "child step", LoggingObjectType.STEP, transObject ) );
      for ( int i = 0; i < LINES; i++ ) {
        ( i % 2 == 0 ? trans : step ).logBasic( String.format( "%s child line %02d", getName(), i ) );
      }
      previousResult.setResult( true );
      return previousResult;
    }
  }

  /** Start, then {@link #ENTRIES} children one after another. */
  private static Job job() {
    JobMeta meta = new JobMeta();
    meta.setName( "spill " + java.util.UUID.randomUUID() );
    JobEntryCopy previous = JobMeta.createStartEntry();
    previous.setName( JobMeta.STRING_SPECIAL_START );
    previous.setDrawn( true );
    meta.addJobEntry( previous );
    for ( int k = 0; k < ENTRIES; k++ ) {
      JobEntryCopy copy = new JobEntryCopy( new Child( String.format( "C%02d", k ) ) );
      copy.setDrawn( true );
      meta.addJobEntry( copy );
      JobHopMeta hop = new JobHopMeta( previous, copy );
      hop.setUnconditional( true );
      meta.addJobHop( hop );
      previous = copy;
    }
    Job job = new Job( null, meta );
    job.setLogLevel( LogLevel.BASIC );
    return job;
  }

  private static int childLinesInBuffer() {
    String all = KettleLogStore.getAppender().getBuffer().toString();
    return all.split( "child line", -1 ).length - 1;
  }

  private EndedRuns store( long maxBytes ) {
    store = new EndedRuns( tmp.getRoot().toPath(), KettleLogStore.getAppender(), new LogChannel( "test" ),
      clock::get, 600_000, 24 * 3_600_000L, maxBytes );
    assertTrue( store.spill.tap( KettleLogStore.getAppender() ) );
    Job.setChildLogKeeper( store.spill::keepChildren );
    return store;
  }

  private void moveLog( EndedRuns store, Job job ) {
    List<EndedRuns.Ended> ended = new ArrayList<>( List.of( new EndedRuns.Ended( "job", "c-1", job.getLogChannelId(),
      null, new java.util.Date( 1_000_000 ), Instant.ofEpochMilli( clock.get() ), () -> { }, () -> { } ) ) );
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( new EndedRuns.Runs() {
      @Override public List<EndedRuns.Ended> ended() {
        return ended;
      }

      @Override public Set<String> going() {
        return Set.of();
      }
    }, false );
  }

  /** Fails on the old code: the children's lines had left the buffer, so the run's log file didn't have them. */
  @Test
  public void theRunsLogFileHasEveryChildLineInOrder() throws Exception {
    EndedRuns store = store( 1L << 30 );
    Job job = job();
    job.run();
    assertEquals( 0, job.getResult().getNrErrors() );
    assertEquals( "the children's lines left the buffer", 0, childLinesInBuffer() );
    assertTrue( "and were kept", store.spill.of( job.getLogChannelId() ).lines() >= ENTRIES * LINES );

    moveLog( store, job );
    RunLogFile file = store.file( "job", "c-1" );
    assertNotNull( file );
    String text = file.read( 1, Integer.MAX_VALUE ).text();
    int at = -1;
    for ( int k = 0; k < ENTRIES; k++ ) {
      for ( int i = 0; i < LINES; i++ ) {
        String line = String.format( "C%02d child line %02d", k, i );
        int next = text.indexOf( line );
        assertTrue( "C" + k + " line " + i + " in order", next > at );
        assertEquals( "C" + k + " line " + i + " once", -1, text.indexOf( line, next + 1 ) );
        at = next;
      }
      int finished = text.indexOf( String.format( "Finished job entry [C%02d]", k ) );
      assertTrue( "the job's own line about C" + k + " comes after its lines", finished < 0 || finished > at );
    }
    assertTrue( text.contains( "Start of job execution" ) );
    assertEquals( "the spill is gone with the move", null, store.spill.of( job.getLogChannelId() ) );
    int starts = text.split( "Start of job execution", -1 ).length - 1;
    assertEquals( "the job's own lines once", 1, starts );
    try ( var files = Files.list( tmp.getRoot().toPath() ) ) {
      assertFalse( files.anyMatch( p -> p.toString().endsWith( ".spill" ) ) );
    }
  }

  /** A busy buffer drops the job's lines while its children's are kept: every line is in the file once, in order. */
  @Test
  public void withABusyBufferEveryLineIsInTheFileOnceInOrder() throws Exception {
    KettleLogStore.init( 100, 0 );
    EndedRuns store = store( 1L << 30 );
    Job job = job();
    job.run();
    assertEquals( 0, job.getResult().getNrErrors() );
    moveLog( store, job );
    String text = store.file( "job", "c-1" ).read( 1, Integer.MAX_VALUE ).text();
    int at = -1;
    for ( int k = 0; k < ENTRIES; k++ ) {
      for ( int i = 0; i < LINES; i++ ) {
        String line = String.format( "C%02d child line %02d", k, i );
        int next = text.indexOf( line );
        assertTrue( "C" + k + " line " + i + " in order", next > at );
        assertEquals( "C" + k + " line " + i + " once", -1, text.indexOf( line, next + 1 ) );
        at = next;
      }
    }
    assertEquals( 1, text.split( "Start of job execution", -1 ).length - 1 );
    assertEquals( 1, text.split( "Job execution finished", -1 ).length - 1 );
    assertFalse( store.file( "job", "c-1" ).lostItsStart() );
  }

  @Test
  public void withoutTheTapTheLinesStayInTheBuffer() {
    RunLogSpill untapped = new RunLogSpill( tmp.getRoot().toPath(), 1L << 30, clock::get );
    Job.setChildLogKeeper( untapped::keepChildren );
    Job job = job();
    job.run();
    assertEquals( ENTRIES * LINES, childLinesInBuffer() );
  }

  @Test
  public void pastTheCapTheLinesStayInTheBuffer() {
    store( 2_000 ); // a few lines' worth
    Job job = job();
    job.run();
    assertEquals( 0, job.getResult().getNrErrors() );
    assertTrue( "the lines that couldn't be kept stayed", childLinesInBuffer() > 0 );
  }

  @Test
  public void withoutLogFilesTheWorkerDefaultGoesBackToN() {
    TrayLoggingDefaults.reset();
    String before = System.getProperty( Const.KETTLE_DISCARD_CHILD_LOG );
    try {
      System.clearProperty( Const.KETTLE_DISCARD_CHILD_LOG );
      TrayLoggingDefaults.apply( System.getProperties() );
      assertEquals( "Y", System.getProperty( Const.KETTLE_DISCARD_CHILD_LOG ) );
      TrayLoggingDefaults.keepChildLog( null );
      assertEquals( "N", System.getProperty( Const.KETTLE_DISCARD_CHILD_LOG ) );

      // the administrator's own Y stays
      TrayLoggingDefaults.reset();
      System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
      TrayLoggingDefaults.apply( System.getProperties() );
      TrayLoggingDefaults.keepChildLog( null );
      assertEquals( "Y", System.getProperty( Const.KETTLE_DISCARD_CHILD_LOG ) );
    } finally {
      TrayLoggingDefaults.DEFAULTS.keySet().stream().filter( k -> !k.equals( Const.KETTLE_DISCARD_CHILD_LOG ) )
        .forEach( System::clearProperty );
      if ( before == null ) {
        System.clearProperty( Const.KETTLE_DISCARD_CHILD_LOG );
      } else {
        System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, before );
      }
      TrayLoggingDefaults.reset();
    }
  }
}
