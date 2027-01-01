/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.core.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.Const;

/** CWDI-650: {@code KETTLE_MAX_LOG_LINES_PER_RUN} caps each run's lines in the buffer, so one run can't push out another's. */
public class PerRunLogCapTest {

  private LoggingRegistry registry;

  @BeforeClass
  public static void initLogStore() {
    if ( !KettleLogStore.isInitialized() ) {
      KettleLogStore.init();
    }
  }

  @Before
  @After
  public void resetRegistry() {
    registry = LoggingRegistry.getInstance();
    registry.reset();
    System.clearProperty( Const.KETTLE_MAX_LOG_LINES_PER_RUN );
  }

  /** A run: a job with one entry and a transformation with one step under the entry. Returns {job, step} channel ids. */
  private String[] run( String name ) {
    String job = registry.registerLoggingSource( new SimpleLoggingObject( name, LoggingObjectType.JOB, null ) );
    String entry = registry.registerLoggingSource(
      new SimpleLoggingObject( name + " entry", LoggingObjectType.JOBENTRY, registry.getLoggingObject( job ) ) );
    String trans = registry.registerLoggingSource(
      new SimpleLoggingObject( name + " trans", LoggingObjectType.TRANS, registry.getLoggingObject( entry ) ) );
    String step = registry.registerLoggingSource(
      new SimpleLoggingObject( name + " step", LoggingObjectType.STEP, registry.getLoggingObject( trans ) ) );
    return new String[] { job, step };
  }

  private static KettleLoggingEvent event( String channelId, String text ) {
    return new KettleLoggingEvent( new LogMessage( text, channelId, LogLevel.BASIC ), System.currentTimeMillis(),
      LogLevel.BASIC );
  }

  private static List<String> lines( LoggingBuffer buffer, String rootId ) {
    List<String> out = new ArrayList<>();
    for ( KettleLoggingEvent e : buffer.getLogBufferFromTo( rootId, false, 0, buffer.getLastBufferLineNr() ) ) {
      out.add( ( (LogMessage) e.getMessage() ).getMessage() );
    }
    return out;
  }

  private static List<Integer> numbers( LoggingBuffer buffer ) {
    List<Integer> out = new ArrayList<>();
    buffer.getBufferIterator().forEachRemaining( l -> out.add( l.getNr() ) );
    return out;
  }

  @Test
  public void aNoisyRunLosesOnlyItsOwnOldestLines() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 100 );
    String[] quiet = run( "quiet" );
    String[] noisy = run( "noisy" );

    for ( int i = 0; i < 1000; i++ ) {
      if ( i % 20 == 0 ) {
        buffer.addLogggingEvent( event( quiet[1], "quiet " + i / 20 ) );
      }
      buffer.addLogggingEvent( event( noisy[i % 2], "noisy " + i ) );
    }

    List<String> q = lines( buffer, quiet[0] );
    assertEquals( 50, q.size() );
    assertEquals( "quiet 0", q.get( 0 ) );
    assertEquals( "quiet 49", q.get( 49 ) );

    // the whole tree counts, job and step lines together; a run may go 1/32 over its cap before it is trimmed back
    List<String> n = lines( buffer, noisy[0] );
    assertTrue( n.size() + " lines", n.size() >= 100 && n.size() <= 100 + LoggingBuffer.slack( 100 ) );
    assertEquals( "noisy " + ( 1000 - n.size() ), n.get( 0 ) );
    assertEquals( "noisy 999", n.get( n.size() - 1 ) );
    assertEquals( 50 + n.size(), buffer.size() );
  }

  @Test
  public void offByDefault() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    assertEquals( 0, buffer.getMaxNrLinesPerRun() );
    String[] r = run( "run" );
    for ( int i = 0; i < 5000; i++ ) {
      buffer.addLogggingEvent( event( r[1], "line " + i ) );
    }
    assertEquals( 5000, buffer.size() );
  }

  @Test
  public void theSharedCapAndLineNumbersStayAsTheyWere() {
    LoggingBuffer buffer = new LoggingBuffer( 120 );
    buffer.setMaxNrLinesPerRun( 100 );
    String[] a = run( "a" );
    String[] b = run( "b" );
    for ( int i = 0; i < 300; i++ ) {
      buffer.addLogggingEvent( event( a[1], "a " + i ) );
      buffer.addLogggingEvent( event( b[1], "b " + i ) );
    }
    // the shared cap of 120 still holds; both runs are under their own cap, so it is the usual newest 120
    assertEquals( 120, buffer.size() );
    List<Integer> nrs = numbers( buffer );
    int last = buffer.getLastBufferLineNr();
    assertEquals( last - 119, (int) nrs.get( 0 ) );
    for ( int i = 1; i < nrs.size(); i++ ) {
      assertEquals( nrs.get( i - 1 ) + 1, (int) nrs.get( i ) );
    }
    assertEquals( "a 240", lines( buffer, a[0] ).get( 0 ) );
    assertEquals( "b 299", lines( buffer, b[0] ).get( 59 ) );
  }

  @Test
  public void aLineNumberIsNeverGivenTwice() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 10 );
    String[] r = run( "run" );
    int before = buffer.getLastBufferLineNr();
    List<Integer> seen = new ArrayList<>();
    for ( int i = 0; i < 50; i++ ) {
      buffer.addLogggingEvent( event( r[1], "l" + i ) );
      seen.add( buffer.getLastBufferLineNr() );
    }
    for ( int i = 1; i < seen.size(); i++ ) {
      assertEquals( seen.get( i - 1 ) + 1, (int) seen.get( i ) );
    }
    assertTrue( seen.get( 0 ) > before );
    assertEquals( seen.subList( 40, 50 ), numbers( buffer ) );
  }

  @Test
  public void aBigCapTrimsInBatches() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 20_000 );
    assertEquals( 625, LoggingBuffer.slack( 20_000 ) );
    String[] r = run( "run" );
    for ( int i = 0; i < 20_625; i++ ) {
      buffer.addLogggingEvent( event( r[1], "l" + i ) );
    }
    assertEquals( 20_625, buffer.size() );
    buffer.addLogggingEvent( event( r[1], "one more" ) );
    assertEquals( 20_000, buffer.size() );
    assertEquals( "l626", lines( buffer, r[0] ).get( 0 ) );
  }

  @Test
  public void linesOfARunsOwnCapGoToTheDropListener() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 10 );
    List<String> dropped = Collections.synchronizedList( new ArrayList<>() );
    buffer.setDropListener( l -> dropped.add( ( (LogMessage) l.getEvent().getMessage() ).getMessage() ) );
    String[] r = run( "run" );
    for ( int i = 0; i < 25; i++ ) {
      buffer.addLogggingEvent( event( r[1], "l" + i ) );
    }
    assertEquals( 15, dropped.size() );
    assertEquals( "l0", dropped.get( 0 ) );
    assertEquals( "l14", dropped.get( 14 ) );
    // the reader of the run's log learns where the cap stopped: the first line kept
    assertEquals( numbers( buffer ).get( 0 ).intValue(), buffer.getRunCapFirstLineNr( r[0] ) );
    assertEquals( 0, buffer.getRunCapFirstLineNr( "no such run" ) );
  }

  /** Lines taken out on purpose (a child discarded, as the Executor steps do) no longer count against the run. */
  @Test
  public void linesTakenOutNoLongerCount() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 100 );
    String[] r = run( "loop" );
    buffer.addLogggingEvent( event( r[0], "first" ) );
    for ( int pass = 0; pass < 50; pass++ ) {
      for ( int i = 0; i < 90; i++ ) {
        buffer.addLogggingEvent( event( r[1], "pass " + pass + " line " + i ) );
      }
      buffer.removeChannelFromBuffer( r[1] );
    }
    List<String> left = lines( buffer, r[0] );
    assertEquals( List.of( "first" ), left );
  }

  @Test
  public void linesOfNoRunAreNotCappedPerRun() {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 10 );
    String general = registry.registerLoggingSource( new SimpleLoggingObject( "General", LoggingObjectType.GENERAL, null ) );
    for ( int i = 0; i < 100; i++ ) {
      buffer.addLogggingEvent( event( general, "g" + i ) );
    }
    assertEquals( 100, buffer.size() );
  }

  @Test
  public void aRunStaysAtItsCapWhenManyThreadsLog() throws Exception {
    LoggingBuffer buffer = new LoggingBuffer( 0 );
    buffer.setMaxNrLinesPerRun( 500 );
    String[] a = run( "a" );
    String[] b = run( "b" );
    ExecutorService pool = Executors.newFixedThreadPool( 8 );
    CountDownLatch go = new CountDownLatch( 1 );
    for ( int t = 0; t < 8; t++ ) {
      final String channel = t % 2 == 0 ? a[1] : a[0];
      pool.submit( () -> {
        go.await();
        for ( int i = 0; i < 20_000; i++ ) {
          buffer.addLogggingEvent( event( channel, "x" ) );
        }
        return null;
      } );
    }
    buffer.addLogggingEvent( event( b[1], "b stays" ) );
    go.countDown();
    pool.shutdown();
    assertTrue( pool.awaitTermination( 60, TimeUnit.SECONDS ) );
    int kept = lines( buffer, a[0] ).size();
    assertTrue( kept + " lines", kept >= 500 && kept <= 500 + LoggingBuffer.slack( 500 ) );
    assertEquals( List.of( "b stays" ), lines( buffer, b[0] ) );
    assertEquals( kept + 1, buffer.size() );
  }

  @Test
  public void theLogStoreReadsTheSetting() {
    System.setProperty( Const.KETTLE_MAX_LOG_LINES_PER_RUN, "20000" );
    try {
      KettleLogStore.init();
      assertEquals( 20000, KettleLogStore.getAppender().getMaxNrLinesPerRun() );
      KettleLogStore.init( 1000, 60 );
      assertEquals( 20000, KettleLogStore.getAppender().getMaxNrLinesPerRun() );
    } finally {
      System.clearProperty( Const.KETTLE_MAX_LOG_LINES_PER_RUN );
      KettleLogStore.init();
    }
    assertEquals( 0, KettleLogStore.getAppender().getMaxNrLinesPerRun() );
  }
}
