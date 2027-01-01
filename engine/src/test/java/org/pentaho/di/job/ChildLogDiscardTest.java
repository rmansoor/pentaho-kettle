/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.job;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.KettleLoggingEventListener;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.job.entry.JobEntryCopy;

/**
 * CWDI-646: with KETTLE_DISCARD_CHILD_LOG=Y, what a Transformation or Job entry ran leaves the log buffer and the
 * registry once its lines are in the entry's result, so a job running a child thousands of times keeps a flat buffer.
 */
public class ChildLogDiscardTest {

  private static String linesBefore;

  @BeforeClass
  public static void init() throws Exception {
    KettleEnvironment.init( false );
    // no line cap: what stays in the buffer is what is measured
    linesBefore = System.getProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES );
    System.setProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES, "0" );
    KettleLogStore.init();
  }

  @AfterClass
  public static void restore() {
    if ( linesBefore == null ) {
      System.clearProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES );
    } else {
      System.setProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES, linesBefore );
    }
    KettleLogStore.init();
  }

  @After
  public void clear() {
    System.clearProperty( Const.KETTLE_DISCARD_CHILD_LOG );
    KettleLogStore.getAppender().clear();
  }

  /** A Transformation entry that runs a "transformation" with one step, both writing lines, without a file. */
  public static class Child extends JobEntryTrans {
    int lines = 20;

    public Child() {
      super( "Child" );
    }

    @Override
    public Result execute( Result previousResult, int nr ) {
      LoggingRegistry registry = LoggingRegistry.getInstance();
      LogChannel trans = new LogChannel( new SimpleLoggingObject( "child trans", LoggingObjectType.TRANS, this ) );
      LoggingObjectInterface transObject = registry.getLoggingObject( trans.getLogChannelId() );
      LogChannel step = new LogChannel( new SimpleLoggingObject( "child step", LoggingObjectType.STEP, transObject ) );
      for ( int i = 0; i < lines; i++ ) {
        ( i % 2 == 0 ? trans : step ).logBasic( "child line " + i );
      }
      previousResult.setResult( true );
      return previousResult;
    }
  }

  private static Job loop( JobEntryCopy work, int passes ) {
    JobMeta meta = new JobMeta();
    meta.setName( "child loop " + java.util.UUID.randomUUID() );
    JobEntryCopy start = JobMeta.createStartEntry();
    start.setName( JobMeta.STRING_SPECIAL_START );
    HopLoopMemoryTest.Counter counter = new HopLoopMemoryTest.Counter();
    counter.stopAfter = passes;
    JobEntryCopy counterCopy = new JobEntryCopy( counter );
    for ( JobEntryCopy copy : List.of( start, work, counterCopy ) ) {
      copy.setDrawn( true );
      meta.addJobEntry( copy );
    }
    meta.addJobHop( new JobHopMeta( start, work ) );
    JobHopMeta toCounter = new JobHopMeta( work, counterCopy );
    toCounter.setUnconditional( true );
    meta.addJobHop( toCounter );
    JobHopMeta back = new JobHopMeta( counterCopy, work );
    back.setUnconditional( false );
    back.setEvaluation( true );
    meta.addJobHop( back );
    Job job = new Job( null, meta );
    job.setLogLevel( LogLevel.BASIC );
    return job;
  }

  /** Runs the job on a thread with room for a deep hop loop. */
  private static void run( Job job ) throws InterruptedException {
    Thread t = new Thread( null, job::run, "deep loop", 1L << 30 );
    t.start();
    t.join( 120_000 );
    assertFalse( t.isAlive() );
  }

  private static int count( String text, String what ) {
    return text.split( what, -1 ).length - 1;
  }

  private static String wholeBuffer() {
    return KettleLogStore.getAppender().getBuffer().toString();
  }

  /** The repro S4 at job level: 6,000 child runs, and the buffer and the registry stay flat. Fails without the change. */
  @Test
  public void withYAJobRunningAChild6000TimesKeepsAFlatBufferAndRegistry() throws Exception {
    System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
    int registryBefore = LoggingRegistry.getInstance().getMap().size();
    int[] heard = new int[ 1 ];
    KettleLoggingEventListener listener = ( KettleLoggingEvent e ) -> {
      if ( String.valueOf( e.getMessage() ).contains( "child line" ) ) {
        heard[ 0 ]++;
      }
    };
    KettleLogStore.getAppender().addLoggingEventListener( listener );
    Job job = loop( new JobEntryCopy( new Child() ), 6000 );
    try {
      run( job );
    } finally {
      KettleLogStore.getAppender().removeLoggingEventListener( listener );
    }

    assertEquals( 0, job.getResult().getNrErrors() );
    assertEquals( "every line still reached the listeners (Tray's live log)", 6000 * 20, heard[ 0 ] );
    assertEquals( "no child line is left in the buffer", 0, count( wholeBuffer(), "child line" ) );
    int registryGrowth = LoggingRegistry.getInstance().getMap().size() - registryBefore;
    assertTrue( "the registry grew by " + registryGrowth, registryGrowth < 20 );
    String text = job.getResult().getLogText();
    assertTrue( "the result still has the last child's lines", text.contains( "child line 19" ) );
  }

  /** CWDI-655: a keeper sees every channel first; when it can't keep the lines they stay in the buffer. */
  @Test
  public void aKeeperSeesTheLinesFirstAndCanKeepThemInTheBuffer() throws Exception {
    System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
    int[] calls = new int[ 1 ];
    Job.setChildLogKeeper( ( job, channels ) -> {
      calls[ 0 ]++;
      return false;
    } );
    try {
      Job job = loop( new JobEntryCopy( new Child() ), 50 );
      run( job );
      assertEquals( 50, calls[ 0 ] );
      assertEquals( 50 * 20, count( wholeBuffer(), "child line" ) );
    } finally {
      Job.setChildLogKeeper( null );
    }
  }

  @Test
  public void withNNothingChanges() throws Exception {
    Job job = loop( new JobEntryCopy( new Child() ), 200 );
    run( job );
    assertEquals( 200 * 20, count( wholeBuffer(), "child line" ) );
    assertTrue( job.getResult().getLogText().contains( "child line 19" ) );
  }

  /**
   * The transformation's and its step's lines and registry entries go; the job's and the entry's stay. No real
   * transformation runs: step plugins and threads made this slow and flaky in a shared JVM.
   */
  @Test
  public void aChildsLinesAndEntriesGoTheJobsAndTheEntrysStay() throws Exception {
    System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
    java.util.Set<String> before = new java.util.HashSet<>( LoggingRegistry.getInstance().getMap().keySet() );
    Child child = new Child();
    Job job = loop( new JobEntryCopy( child ), 30 );
    job.getLogChannel().logBasic( "the job's own line" );
    run( job );

    assertEquals( 0, job.getResult().getNrErrors() );
    assertEquals( 0, count( wholeBuffer(), "child line" ) );
    assertTrue( "the job's own lines stay",
      KettleLogStore.getAppender().getBuffer( job.getLogChannelId(), false ).toString().contains( "the job's own line" ) );
    LoggingRegistry registry = LoggingRegistry.getInstance();
    assertTrue( "the job stays in the registry", registry.getMap().containsKey( job.getLogChannelId() ) );
    for ( java.util.Map.Entry<String, LoggingObjectInterface> e : registry.getMap().entrySet() ) {
      String name = e.getValue().getObjectName();
      assertFalse( "left in the registry: " + name, !before.contains( e.getKey() )
        && ( "child trans".equals( name ) || "child step".equals( name ) ) );
    }
    assertTrue( job.getResult().getLogText().contains( "child line 19" ) );
  }
}
