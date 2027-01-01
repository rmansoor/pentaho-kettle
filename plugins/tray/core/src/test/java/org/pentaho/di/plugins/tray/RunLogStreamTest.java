/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.core.util.HttpClientManager;

/**
 * The run's log lines streamed to Tray for its kept log (CWDI-651): every line the run's log file gets, in the buffer's
 * order, each with the number of the one before; a gap instead of lines out of order or a full queue.
 */
public class RunLogStreamTest {

  /** A pusher that keeps what it is given instead of sending it. */
  static final class Recorder extends RunEventPusher {
    final List<Map<String, Object>> lines = new CopyOnWriteArrayList<>();
    volatile int room = Integer.MAX_VALUE;
    volatile String state;
    volatile Map<String, Object> end;

    Recorder() {
      super( "http://127.0.0.1:1", "token-0123456789abcdef", "6f1c2d7e-0001-4a1b-8c2d-000000000651", "w1", "carte-1",
        () -> null, TrayCallGuard.SYSTEM_CLOCK, new LogChannel( "test" ), HttpClientManager.getInstance().createBuilder().build(),
        Executors.newSingleThreadScheduledExecutor() );
    }

    @Override
    boolean offerLine( Map<String, Object> data ) {
      if ( room <= 0 ) {
        return false;
      }
      room--;
      lines.add( data );
      return true;
    }

    @Override
    public void enqueue( String kind, Map<String, Object> source, Map<String, Object> data ) {
      // the live events are RunEventAttacherTest's
    }

    @Override
    void finish( String state, Map<String, Object> endData ) {
      this.state = state;
      this.end = endData;
    }

    List<Integer> nrs() {
      return lines.stream().map( d -> (Integer) d.get( "nr" ) ).collect( Collectors.toList() );
    }

    List<String> texts() {
      return lines.stream().map( d -> (String) d.get( "text" ) ).collect( Collectors.toList() );
    }
  }

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  /** Kettle's registry gives equal subjects one channel: each test has its own run. */
  private static final java.util.concurrent.atomic.AtomicInteger RUNS = new java.util.concurrent.atomic.AtomicInteger();
  private RunEventAttacher.LogRelay relay;

  @After
  public void stopRelay() {
    if ( relay != null ) {
      relay.stop();
    }
  }

  private static LoggingBuffer buffer() {
    return KettleLogStore.getAppender();
  }

  private RunLogStream stream( LogChannel runLog, Recorder pusher ) {
    RunLogStream stream = new RunLogStream( "trans/carte-651", pusher, buffer() );
    relay = RunEventAttacher.LogRelay.start( runLog.getLogChannelId(), pusher, stream );
    return stream;
  }

  @Test
  public void theRunsLinesGoInTheBuffersOrderAsTheRunsLogFileHasThem() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    runLog.setLogLevel( LogLevel.ROWLEVEL );
    SimpleLoggingObject run = new SimpleLoggingObject( "load_dw-run", LoggingObjectType.TRANS, null );
    run.setLogChannelId( runLog.getLogChannelId() );
    LogChannel stepLog = new LogChannel( new SimpleLoggingObject( "Table output", LoggingObjectType.STEP, run ) );
    LogChannel otherRun = new LogChannel( "someone_elses_run-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );

    runLog.logBasic( "Starting the transformation" );
    otherRun.logBasic( "not this run's" );
    stepLog.logError( "Couldn't open the connection" );
    runLog.logRowlevel( "Read row: [42]" ); // the log file has these too
    stream.pump();
    assertTrue( "a line goes out one pump after it was made, so that lines logged at once can't overtake it",
      pusher.lines.isEmpty() );
    stream.pump();

    List<KettleLoggingEvent> expected = buffer().getLogBufferFromTo( runLog.getLogChannelId(), false, 0,
      buffer().getLastBufferLineNr() );
    assertEquals( 3, expected.size() );
    assertEquals( expected.stream().map( e -> buffer().getLayout().format( e ) ).collect( Collectors.toList() ),
      pusher.texts() );
    assertEquals( expected.stream().map( KettleLoggingEvent::getBufferLineNr ).collect( Collectors.toList() ),
      pusher.nrs() );
    assertEquals( 0, pusher.lines.get( 0 ).get( "prev" ) );
    assertEquals( pusher.nrs().get( 0 ), pusher.lines.get( 1 ).get( "prev" ) );
    assertEquals( pusher.nrs().get( 1 ), pusher.lines.get( 2 ).get( "prev" ) );
  }

  @Test
  public void linesLoggedBeforeTheRelayStartedAreStreamedToo() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    runLog.logBasic( "Dispatching started" ); // prepareExecution logs before the relay is attached
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );
    runLog.logBasic( "Started" );
    stream.pump();
    stream.pump();

    assertEquals( 2, pusher.lines.size() );
    assertTrue( pusher.texts().get( 0 ).contains( "Dispatching started" ) );
    assertTrue( pusher.texts().get( 1 ).contains( "Started" ) );
  }

  @Test
  public void aLineThatComesAfterLaterOnesWentStopsTheStreamAndMarksTheGap() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );
    runLog.logBasic( "one" );
    runLog.logBasic( "two" );
    stream.pump();
    stream.pump();
    int two = pusher.nrs().get( 1 );

    // a step thread that was given its number before "two" and told the listeners only now
    KettleLoggingEvent late = event( runLog, "late", two - 1 );
    stream.heard( late );
    runLog.logBasic( "three" );
    stream.pump();
    stream.pump();
    stream.end( -1 );

    assertEquals( "nothing more is streamed", 2, pusher.lines.size() );
    assertEquals( two - 1, pusher.end.get( "gapFrom" ) );
  }

  @Test
  public void aFullQueueStopsTheStreamInsteadOfWaitingAndTrayFetchesTheRest() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    pusher.room = 2;
    RunLogStream stream = stream( runLog, pusher );
    for ( int i = 0; i < 5; i++ ) {
      runLog.logBasic( "line " + i );
    }
    stream.pump();
    stream.pump();
    runLog.logBasic( "after the gap" );
    stream.pump();
    stream.pump();
    stream.end( -1 );

    assertEquals( 2, pusher.lines.size() );
    int third = buffer().getLogBufferFromTo( runLog.getLogChannelId(), false, 0, buffer().getLastBufferLineNr() )
      .get( 2 ).getBufferLineNr();
    assertEquals( third, pusher.end.get( "gapFrom" ) );
  }

  @Test
  public void aLineOver16KiBIsCutWithAMarker() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );
    runLog.logBasic( "é".repeat( 20_000 ) );
    stream.pump();
    stream.pump();

    String text = pusher.texts().get( 0 );
    assertTrue( text.endsWith( RunLogStream.CUT ) );
    assertTrue( text.getBytes( StandardCharsets.UTF_8 ).length <= RunLogStream.MAX_LINE );
    assertFalse( "no half character", text.contains( "\uFFFD" ) );
  }

  @Test
  public void theEndSaysTheLastLineOfTheRunsLogFile() throws Exception {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );
    runLog.logBasic( "one" );
    runLog.logBasic( "two" );
    int two = buffer().getLastBufferLineNr();
    stream.ended( "finished" );
    runLog.logBasic( "after the file was written" );

    RunLogStream.logWritten( "trans/carte-651", two );
    assertTrue( StubTray.await( () -> pusher.end != null, 5000 ) );

    assertEquals( "finished", pusher.state );
    assertEquals( two, pusher.end.get( "lastLine" ) );
    assertNull( pusher.end.get( "gapFrom" ) );
    assertEquals( "the lines up to the file's last, pumped at once", 2, pusher.lines.size() );
    assertEquals( two, (int) pusher.nrs().get( 1 ) );
  }

  @Test
  public void withoutWordOfTheFileTheEndAsksTrayToFetchWhatFollows() {
    LogChannel runLog = new LogChannel( "load_dw-" + RUNS.incrementAndGet() );
    Recorder pusher = new Recorder();
    RunLogStream stream = stream( runLog, pusher );
    runLog.logBasic( "one" );
    stream.end( -1 );

    int one = pusher.nrs().get( 0 );
    assertEquals( one, pusher.end.get( "lastLine" ) );
    assertEquals( one + 1, pusher.end.get( "gapFrom" ) );
  }

  private static KettleLoggingEvent event( LogChannel channel, String text, int nr ) {
    KettleLoggingEvent e = new KettleLoggingEvent( new LogMessage( text, channel.getLogChannelId(), LogLevel.BASIC ),
      System.currentTimeMillis(), LogLevel.BASIC );
    e.setBufferLineNr( nr );
    return e;
  }
}
