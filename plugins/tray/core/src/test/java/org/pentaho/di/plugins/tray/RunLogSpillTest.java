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
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.logging.BufferLine;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;

/** CWDI-657: the lines a busy buffer drops before the run ends are still in the run's log file. */
public class RunLogSpillTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  /** Starts after the runs' channels are made, so none of them counts as begun before the tap. */
  private final AtomicLong clock = new AtomicLong( 0 );
  private EndedRuns store;

  @Before
  public void smallBuffer() {
    LoggingRegistry.getInstance().reset();
    KettleLogStore.init( 200, 0 ); // a busy worker: its buffer holds the last 200 lines
  }

  @After
  public void restore() {
    if ( store != null ) {
      store.spill.untap();
    }
    EndedRuns.use( null );
    LoggingRegistry.getInstance().reset();
    KettleLogStore.init();
  }

  private static LoggingBuffer buffer() {
    return KettleLogStore.getAppender();
  }

  private EndedRuns store( long maxBytes ) {
    store = new EndedRuns( tmp.getRoot().toPath(), buffer(), new LogChannel( "test" ), clock::get, 600_000,
      24 * 3_600_000L, maxBytes );
    return store;
  }

  private final java.util.Map<String, LogChannel[]> channels = new java.util.HashMap<>();

  /** A run Carte holds (its parent is Carte), with a step; returns its channel. */
  private String run( String name ) {
    SimpleLoggingObject carte = new SimpleLoggingObject( "carte", LoggingObjectType.CARTE, null );
    SimpleLoggingObject root = new SimpleLoggingObject( name, LoggingObjectType.TRANS, carte );
    root.setContainerObjectId( name + "-container" );
    LogChannel runLog = new LogChannel( root );
    String id = runLog.getLogChannelId();
    LogChannel stepLog = new LogChannel( new SimpleLoggingObject( "step", LoggingObjectType.STEP,
      LoggingRegistry.getInstance().getLoggingObject( id ) ) );
    channels.put( id, new LogChannel[] { runLog, stepLog } );
    return id;
  }

  private void log( String id, String name, int from, int to ) {
    LogChannel[] c = channels.get( id );
    for ( int i = from; i < to; i++ ) {
      c[ i % 2 ].logBasic( String.format( "%s line %05d", name, i ) );
    }
  }

  /** The buffer's lines of a run, without those of other tests' channels. */
  private static List<BufferLine> linesOf( String id ) {
    Set<String> ids = new java.util.HashSet<>( LoggingRegistry.getInstance().getLogChannelChildren( id ) );
    List<BufferLine> lines = new ArrayList<>();
    buffer().getBufferIterator().forEachRemaining( l -> {
      if ( l.getEvent().getMessage() instanceof org.pentaho.di.core.logging.LogMessageInterface m
        && ids.contains( m.getLogChannelId() ) ) {
        lines.add( l );
      }
    } );
    return lines;
  }

  private void move( EndedRuns store, String carteId, String id ) {
    clock.set( 10_000 );
    List<EndedRuns.Ended> ended = new ArrayList<>( List.of( new EndedRuns.Ended( "trans", carteId, id, null,
      new Date( 1 ), Instant.ofEpochMilli( 1 ), () -> { }, () -> { } ) ) );
    store.sweep( new EndedRuns.Runs() {
      @Override public List<EndedRuns.Ended> ended() {
        return ended;
      }

      @Override public Set<String> going() {
        return Set.of();
      }
    }, false );
  }

  private static void assertInOrder( String text, String name, int lines ) {
    int at = -1;
    for ( int i = 0; i < lines; i++ ) {
      String line = String.format( "%s line %05d\n", name, i );
      int next = text.indexOf( line );
      assertTrue( name + " line " + i + " in order", next > at );
      assertEquals( name + " line " + i + " once", -1, text.indexOf( line, next + 1 ) );
      at = next;
    }
  }

  /** Fails on the old code: the file had only the run's last 200 lines, and said it had lost its start. */
  @Test
  public void theLinesABusyBufferDroppedAreInTheRunsLogFile() throws Exception {
    EndedRuns store = store( 1L << 30 );
    String a = run( "a" );
    String b = run( "b" );
    assertTrue( store.spill.tap( buffer() ) );
    for ( int k = 0; k < 10; k++ ) { // two runs logging at once
      log( a, "a", k * 100, k * 100 + 100 );
      log( b, "b", k * 30, k * 30 + 30 );
    }
    assertTrue( "most of a's lines left the buffer", buffer().size() <= 200 );

    move( store, "carte-a", a );
    RunLogFile file = store.file( "trans", "carte-a" );
    assertNotNull( file );
    assertEquals( 1000, file.lines() );
    assertFalse( file.lostItsStart() );
    RunLogReader.Page page = file.read( 1, Integer.MAX_VALUE );
    assertFalse( page.truncated() );
    assertInOrder( page.text(), "a", 1000 );
    assertFalse( page.text().contains( "b line" ) );
    assertEquals( "a's spill is gone with the move", null, store.spill.of( a ) );
    assertNotNull( "b's is kept for b", store.spill.of( b ) );
  }

  @Test
  public void aLineInTheBufferAndInTheSpillIsWrittenOnce() throws Exception {
    EndedRuns store = store( 1L << 30 );
    String a = run( "a" );
    store.spill.tap( buffer() );
    log( a, "a", 0, 50 );
    // as if the buffer dropped these while the run's lines were copied
    List<BufferLine> copy = linesOf( a );
    store.spill.keep( copy.subList( 0, 20 ) );

    move( store, "carte-a", a );
    assertInOrder( store.file( "trans", "carte-a" ).read( 1, Integer.MAX_VALUE ).text(), "a", 50 );
  }

  @Test
  public void linesThatCameOutOfOrderAreWrittenInOrder() throws Exception {
    EndedRuns store = store( 1L << 30 );
    String a = run( "a" );
    store.spill.tap( buffer() );
    log( a, "a", 0, 60 );
    List<BufferLine> lines = linesOf( a );
    store.spill.keep( lines.subList( 30, 60 ) ); // two threads dropped lines at once: the later ones came first
    store.spill.keep( lines.subList( 0, 30 ) );
    buffer().clear();

    move( store, "carte-a", a );
    RunLogFile file = store.file( "trans", "carte-a" );
    assertEquals( 60, file.lines() );
    assertInOrder( file.read( 1, Integer.MAX_VALUE ).text(), "a", 60 );
  }

  @Test
  public void aSpillPastTheCapSaysTheLogLostLines() throws Exception {
    RunLogSpill spill = new RunLogSpill( tmp.getRoot().toPath(), 3_000, clock::get ); // a few lines' worth
    String a = run( "a" );
    spill.tap( buffer() );
    try {
      log( a, "a", 0, 1000 );
      RunLogFile file = RunLogFile.writeAll( tmp.getRoot().toPath(), buffer(), List.of( new RunLogFile.Target( "a",
        new java.util.HashSet<>( LoggingRegistry.getInstance().getLogChannelChildren( a ) ), new Date( 1 ), a ) ), 1,
        () -> spill.flush( 5_000 ), spill ).get( 0 );
      assertTrue( file.lostItsStart() );
    } finally {
      spill.untap();
    }
  }

  @Test
  public void aFullQueueSaysTheLogsOfRunsGoingThenLostLines() {
    RunLogSpill spill = new RunLogSpill( tmp.getRoot().toPath(), 1L << 30, clock::get );
    assertTrue( spill.tap( new LoggingBuffer( 10 ) ) );
    spill.untap(); // no thread takes from the queue
    BufferLine line = new BufferLine( new org.pentaho.di.core.logging.KettleLoggingEvent( "x", 1, null ) );
    clock.set( 5 );
    for ( int i = 0; i <= RunLogSpill.QUEUE; i++ ) {
      spill.dropped( line );
    }
    assertFalse( spill.whole( "any", new Date( 1 ) ) );
  }

  @Test
  public void aRunsLinesGoToTheTopTransformationOrJobAboveThem() {
    String top = run( "top" );
    LoggingRegistry registry = LoggingRegistry.getInstance();
    LoggingObjectInterface topObject = registry.getLoggingObject( top );
    String sub = registry.registerLoggingSource( new SimpleLoggingObject( "sub", LoggingObjectType.JOB, topObject ) );
    String step = registry.registerLoggingSource( new SimpleLoggingObject( "step", LoggingObjectType.STEP,
      registry.getLoggingObject( sub ) ) );
    RunLogSpill spill = new RunLogSpill( tmp.getRoot().toPath(), 1L << 30, clock::get );
    assertEquals( top, spill.rootOf( step ) );
    assertEquals( top, spill.rootOf( top ) );
  }

  @Test
  public void startingDeletesNothingButItsOwnSpills() throws Exception {
    EndedRuns store = store( 1L << 30 );
    String a = run( "a" );
    store.spill.tap( buffer() );
    log( a, "a", 0, 500 );
    assertTrue( store.spill.flush( 5_000 ) );
    assertTrue( store.spill.count() > 0 );
    store.spill.expire( Long.MAX_VALUE );
    assertEquals( 0, store.spill.count() );
    try ( var files = Files.list( tmp.getRoot().toPath() ) ) {
      assertFalse( files.anyMatch( p -> p.toString().endsWith( ".spill" ) ) );
    }
  }
}
