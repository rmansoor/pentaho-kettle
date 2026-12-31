/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.job;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.RowMetaAndData;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.job.entry.JobEntryBase;
import org.pentaho.di.job.entry.JobEntryCopy;
import org.pentaho.di.job.entry.JobEntryInterface;

/** CWDI-644: a loop drawn with a hop back, the result rows cap and the warning on deep hop loops. */
public class HopLoopMemoryTest {

  @BeforeClass
  public static void init() throws Exception {
    KettleEnvironment.init( false );
  }

  @After
  public void clear() {
    System.clearProperty( Const.KETTLE_HOP_LOOP_WARNING_DEPTH );
    System.clearProperty( Const.KETTLE_MAX_RESULT_ROWS );
  }

  /** Like a transformation entry: clears the result it gets, writes lines, and says whether to go round again. */
  public static class Pass extends JobEntryBase implements Cloneable, JobEntryInterface {
    final AtomicInteger passes = new AtomicInteger();
    final List<Result> results = new ArrayList<>();
    int stopAfter;
    int linesPerPass;

    public Pass() {
      super( "Pass", "" );
    }

    @Override
    public Result execute( Result previousResult, int nr ) {
      previousResult.clear();
      for ( int i = 0; i < linesPerPass; i++ ) {
        logBasic( "Processed 10000 rows from SALES_FACT, batch " + i );
      }
      synchronized ( results ) {
        results.add( previousResult );
      }
      previousResult.setResult( passes.incrementAndGet() < stopAfter );
      return previousResult;
    }

    @Override
    public boolean evaluates() {
      return true;
    }

    @Override
    public Object clone() {
      return super.clone();
    }
  }

  private static Job loop( Pass pass ) {
    JobMeta meta = new JobMeta();
    meta.setName( "hop loop " + java.util.UUID.randomUUID() ); // its own log channel
    JobEntryCopy start = JobMeta.createStartEntry();
    JobEntryCopy passCopy = new JobEntryCopy( pass );
    JobEntryCopy back = JobMeta.createDummyEntry();
    back.setName( "Back" );
    start.setName( JobMeta.STRING_SPECIAL_START );
    for ( JobEntryCopy copy : List.of( start, passCopy, back ) ) {
      copy.setDrawn( true );
    }
    meta.addJobEntry( start );
    meta.addJobEntry( passCopy );
    meta.addJobEntry( back );
    meta.addJobHop( new JobHopMeta( start, passCopy ) );
    JobHopMeta onTrue = new JobHopMeta( passCopy, back );
    onTrue.setUnconditional( false );
    onTrue.setEvaluation( true );
    meta.addJobHop( onTrue );
    JobHopMeta backHop = new JobHopMeta( back, passCopy );
    backHop.setUnconditional( true );
    meta.addJobHop( backHop );
    Job job = new Job( null, meta );
    job.setLogLevel( LogLevel.BASIC );
    return job;
  }

  /**
   * The live repro: each pass's result has its own log text (the entry clears it), and the hop recursion kept them all
   * on the stack: ~585 KB a pass, a 256 MB worker out of memory after ~200 passes. Now each pass's text is let go of
   * once the next entry has its copy; only the last pass keeps its text.
   */
  @Test
  public void eachPassLetsGoOfItsLogTextOnceTheNextEntryHasIt() throws Exception {
    Pass pass = new Pass();
    pass.stopAfter = 200;
    pass.linesPerPass = 20;
    Job job = loop( pass );
    job.run();

    assertEquals( 200, pass.passes.get() );
    assertEquals( 0, job.getResult().getNrErrors() );
    List<Result> results = pass.results;
    for ( int i = 0; i < results.size() - 1; i++ ) {
      assertEquals( "pass " + i + " still holds its log text", 0, results.get( i ).getLogText().length() );
    }
    String last = results.get( results.size() - 1 ).getLogText();
    assertTrue( last, last.contains( "batch 19" ) );
  }

  /** The live job: a real Transformation entry and a Delay entry in a hop loop. */
  @Test
  public void aRealTransformationLoopLetsGoOfEachPass() throws Exception {
    java.io.File ktr = java.io.File.createTempFile( "cwdi644-pass", ".ktr" );
    ktr.deleteOnExit();
    java.nio.file.Files.writeString( ktr.toPath(), PASS_KTR );
    JobMeta meta = new JobMeta();
    meta.setName( "trans loop " + java.util.UUID.randomUUID() );
    JobEntryCopy start = JobMeta.createStartEntry();
    start.setName( JobMeta.STRING_SPECIAL_START );
    org.pentaho.di.job.entries.trans.JobEntryTrans trans = new org.pentaho.di.job.entries.trans.JobEntryTrans( "Pass" );
    trans.setFileName( ktr.getAbsolutePath() );
    trans.setSpecificationMethod( org.pentaho.di.core.ObjectLocationSpecificationMethod.FILENAME );
    JobEntryCopy transCopy = new JobEntryCopy( trans );
    Counter counter = new Counter();
    counter.stopAfter = 30;
    JobEntryCopy counterCopy = new JobEntryCopy( counter );
    for ( JobEntryCopy copy : List.of( start, transCopy, counterCopy ) ) {
      copy.setDrawn( true );
      meta.addJobEntry( copy );
    }
    meta.addJobHop( new JobHopMeta( start, transCopy ) );
    JobHopMeta toCounter = new JobHopMeta( transCopy, counterCopy );
    toCounter.setUnconditional( true );
    meta.addJobHop( toCounter );
    JobHopMeta back = new JobHopMeta( counterCopy, transCopy );
    back.setUnconditional( false );
    back.setEvaluation( true );
    meta.addJobHop( back );
    Job job = new Job( null, meta );
    job.setLogLevel( LogLevel.BASIC );
    List<Result> transResults = new ArrayList<>();
    job.addJobEntryListener( new JobEntryListener() {
      @Override public void beforeExecution( Job j, JobEntryCopy c, JobEntryInterface e ) { }
      @Override public void afterExecution( Job j, JobEntryCopy c, JobEntryInterface e, Result r ) {
        if ( c == transCopy || "Pass".equals( c.getName() ) ) {
          transResults.add( r );
        }
      }
    } );
    job.run();
    assertEquals( 0, job.getResult().getNrErrors() );
    assertEquals( 30, transResults.size() );
    for ( int i = 0; i < transResults.size() - 1; i++ ) {
      assertEquals( "pass " + i + " still holds its log text", 0, transResults.get( i ).getLogText().length() );
    }
  }

  /** Goes round again until it has run stopAfter times; keeps the result it gets, like Delay. */
  public static class Counter extends JobEntryBase implements Cloneable, JobEntryInterface {
    final AtomicInteger runs = new AtomicInteger();
    int stopAfter;

    public Counter() {
      super( "Counter", "" );
    }

    @Override
    public Result execute( Result previousResult, int nr ) {
      previousResult.setResult( runs.incrementAndGet() < stopAfter );
      return previousResult;
    }

    @Override
    public boolean evaluates() {
      return true;
    }

    @Override
    public Object clone() {
      return super.clone();
    }
  }

  private static final String PASS_KTR = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<transformation>"
    + "<info><name>pass</name><trans_type>Normal</trans_type><directory>/</directory><parameters/></info>"
    + "<order><hop><from>Rows</from><to>Log</to><enabled>Y</enabled></hop></order>"
    + "<step><name>Rows</name><type>RowGenerator</type><distribute>Y</distribute><copies>1</copies>"
    + "<fields><field><name>msg</name><type>String</type><nullif>Processed 10000 rows</nullif><length>-1</length>"
    + "<precision>-1</precision><set_empty_string>N</set_empty_string></field></fields>"
    + "<limit>50</limit><never_ending>N</never_ending><interval_in_ms>5000</interval_in_ms><row_time_field/>"
    + "<last_time_field/></step>"
    + "<step><name>Log</name><type>WriteToLog</type><distribute>Y</distribute><copies>1</copies>"
    + "<loglevel>log_level_basic</loglevel><displayHeader>N</displayHeader><limitRows>N</limitRows>"
    + "<limitRowsNumber>0</limitRowsNumber><logmessage/><fields><field><name>msg</name></field></fields></step>"
    + "</transformation>";

  @Test
  public void aDeepHopLoopIsWarnedAboutOncePerRun() throws Exception {
    System.setProperty( Const.KETTLE_HOP_LOOP_WARNING_DEPTH, "100" );
    Pass pass = new Pass();
    pass.stopAfter = 150; // 300 entries deep
    pass.linesPerPass = 1;
    Job job = loop( pass );
    job.run();
    String log = KettleLogStore.getAppender().getBuffer( job.getLogChannelId(), false ).toString();
    int warnings = log.split( "one after another through hops", -1 ).length - 1;
    assertEquals( 1, warnings );
  }

  /**
   * Live: after ~1,000 passes the job thread ran out of stack, and each of the ~2,000 frames logged the whole
   * StackOverflowError on the way up, which then filled the heap too. Now the job fails once, with a clear message.
   */
  @Test
  public void aHopLoopThatRunsOutOfStackFailsOnceWithAClearMessage() throws Exception {
    Pass pass = new Pass();
    pass.stopAfter = Integer.MAX_VALUE;
    pass.linesPerPass = 0;
    Job job = loop( pass );
    Thread runner = new Thread( null, job::run, "small stack", 256 * 1024 );
    runner.start();
    runner.join( 120_000 );
    assertFalse( runner.isAlive() );
    assertTrue( job.getResult() == null || job.getResult().getNrErrors() > 0 || !job.getResult().getResult() );
    String log = KettleLogStore.getAppender().getBuffer( job.getLogChannelId(), false ).toString();
    // Job.run logs it once: its message, then the exception (which says the same)
    int said = log.split( "ran out of stack after", -1 ).length - 1;
    assertTrue( "said " + said + " times", said >= 1 && said <= 2 );
    assertFalse( log.contains( "StackOverflowError" ) );
  }

  @Test
  public void noWarningForAShortLoop() throws Exception {
    Pass pass = new Pass();
    pass.stopAfter = 10;
    pass.linesPerPass = 1;
    Job job = loop( pass );
    job.run();
    String log = KettleLogStore.getAppender().getBuffer( job.getLogChannelId(), false ).toString();
    assertFalse( log.contains( "one after another through hops" ) );
  }

  @Test
  public void tooManyResultRowsFailTheEntryWithTheSettingsName() {
    System.setProperty( Const.KETTLE_MAX_RESULT_ROWS, "1000" );
    Pass entry = new Pass();
    Result result = new Result();
    result.setResult( true );
    for ( int i = 0; i < 1000; i++ ) {
      result.getRows().add( new RowMetaAndData() );
    }
    assertTrue( Job.checkResultRows( result, entry, new LogChannel( "test" ) ) );
    assertTrue( result.getResult() );

    result.getRows().add( new RowMetaAndData() );
    LogChannel log = new LogChannel( "rows cap" );
    assertFalse( Job.checkResultRows( result, entry, log ) );
    assertFalse( result.getResult() );
    assertEquals( 1, result.getNrErrors() );
    String text = KettleLogStore.getAppender().getBuffer( log.getLogChannelId(), false ).toString();
    assertTrue( text, text.contains( "KETTLE_MAX_RESULT_ROWS=1000" ) );
  }

  @Test
  public void noRowsCapByDefault() {
    Result result = new Result();
    result.setResult( true );
    for ( int i = 0; i < 5000; i++ ) {
      result.getRows().add( new RowMetaAndData() );
    }
    assertTrue( Job.checkResultRows( result, new Pass(), new LogChannel( "test" ) ) );
  }
}
