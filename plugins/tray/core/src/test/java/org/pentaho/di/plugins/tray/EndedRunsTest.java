/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;

/** CWDI-645: an ended run's log moves to a file, and the run leaves Kettle's buffer and then Carte. */
public class EndedRunsTest {

  private static final long GRACE = 600_000;
  private static final long KEEP = 24 * 3_600_000L;

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private final AtomicLong clock = new AtomicLong( 1_000_000 );
  private final List<EndedRuns.Ended> ended = new ArrayList<>();
  private final Set<String> going = new HashSet<>();
  private final AtomicInteger removed = new AtomicInteger();
  private final AtomicInteger remembered = new AtomicInteger();
  private final EndedRuns.Runs carte = new EndedRuns.Runs() {
    @Override public List<EndedRuns.Ended> ended() {
      return new ArrayList<>( ended );
    }

    @Override public Set<String> going() {
      return going;
    }
  };

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  @Before
  @After
  public void clean() {
    LoggingRegistry.getInstance().reset();
    EndedRuns.use( null );
  }

  private static LoggingBuffer buffer() {
    return KettleLogStore.getAppender();
  }

  /** A run with a step, both logging; returns the run's channel id. */
  private static String run( String name, int lines ) {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    SimpleLoggingObject root = new SimpleLoggingObject( name, LoggingObjectType.TRANS, null );
    root.setContainerObjectId( name + "-container" );
    String id = registry.registerLoggingSource( root );
    LoggingObjectInterface parent = registry.getLoggingObject( id );
    LogChannel runLog = new LogChannel( parent );
    LogChannel stepLog = new LogChannel( new SimpleLoggingObject( "step", LoggingObjectType.STEP, parent ) );
    for ( int i = 0; i < lines; i++ ) {
      ( i % 2 == 0 ? runLog : stepLog ).logBasic( String.format( "%s line %05d", name, i ) );
    }
    return id;
  }

  private static int linesInBuffer( String channelId ) {
    return buffer().getLogBufferFromTo( channelId, false, 0, buffer().getLastBufferLineNr() ).size();
  }

  private EndedRuns store( long maxBytes ) {
    return new EndedRuns( tmp.getRoot().toPath(), buffer(), new LogChannel( "test" ), clock::get, GRACE, KEEP,
      maxBytes );
  }

  private EndedRuns.Ended ended( String carteId, String channelId, long endedAt ) {
    return ended( carteId, channelId, null, endedAt );
  }

  private EndedRuns.Ended ended( String carteId, String channelId, List<String> noted, long endedAt ) {
    return new EndedRuns.Ended( "trans", carteId, channelId, noted, null, Instant.ofEpochMilli( endedAt ),
      remembered::incrementAndGet, () -> {
        removed.incrementAndGet();
        ended.removeIf( e -> e.carteId().equals( carteId ) );
      } );
  }

  private static long files( Path dir ) throws Exception {
    try ( Stream<Path> s = Files.list( dir ) ) {
      return s.count();
    }
  }

  /** CWDI-651: the stream of the run's log ends at the file's last line, so Tray knows whether it has all of it. */
  @Test
  public void aStreamedRunHearsTheLastLineOfItsFile() throws Exception {
    String id = run( "ended", 5 );
    List<org.pentaho.di.core.logging.KettleLoggingEvent> lines =
      buffer().getLogBufferFromTo( id, false, 0, buffer().getLastBufferLineNr() );
    int last = lines.get( lines.size() - 1 ).getBufferLineNr();
    run( "after", 3 );
    RunLogStreamTest.Recorder pusher = new RunLogStreamTest.Recorder();
    new RunLogStream( EndedRuns.key( "trans", "carte-1" ), pusher, buffer() ).ended( "finished" );
    EndedRuns store = store( 1L << 30 );
    ended.add( ended( "carte-1", id, clock.get() ) );

    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );

    assertEquals( last, store.file( "trans", "carte-1" ).lastLineOfRun() );
    assertTrue( StubTray.await( () -> pusher.end != null, 5000 ) );
    assertEquals( last, pusher.end.get( "lastLine" ) );
  }

  @Test
  public void anEndedRunsLogMovesToAFileThenTheRunLeavesCarteAfterTheGraceTime() throws Exception {
    String neighbour = run( "neighbour", 10 );
    String id = run( "ended", 100 );
    RunLogReader.Page before = new RunLogReader( buffer(), RunLogReader.MAX_BYTES ).read( id, null, 0 );
    EndedRuns store = store( 1L << 30 );
    ended.add( ended( "carte-1", id, clock.get() ) );

    clock.addAndGet( EndedRuns.SETTLE_MS - 1 );
    store.sweep( carte, false );
    assertNull( "its finish listeners may still read the buffer", store.file( "trans", "carte-1" ) );
    assertEquals( 100, linesInBuffer( id ) );

    clock.addAndGet( 1 );
    assertEquals( 0, store.sweep( carte, false ) );
    RunLogFile file = store.file( "trans", "carte-1" );
    assertNotNull( file );
    assertEquals( 100, file.lines() );
    assertEquals( 1, remembered.get() );
    assertEquals( "its lines left the buffer", 0, linesInBuffer( id ) );
    assertNull( "and its registry entries", LoggingRegistry.getInstance().getLoggingObject( id ) );
    assertEquals( "a neighbour keeps its lines", 10, linesInBuffer( neighbour ) );
    assertEquals( 0, removed.get() );

    RunLogReader.Page after = file.read( 0, RunLogReader.MAX_BYTES );
    assertEquals( before.text(), after.text() );
    assertEquals( before.nextLine(), after.nextLine() );

    clock.addAndGet( GRACE );
    assertEquals( 1, store.sweep( carte, false ) );
    assertEquals( 1, removed.get() );
    assertNotNull( "the file stays after Carte let the run go", store.file( "trans", "carte-1" ) );
  }

  /** Every page from the file is the page the buffer gave: text, next line, truncated and more. */
  @Test
  public void pagesFromTheFileAreThoseOfTheBuffer() throws Exception {
    run( "before", 7 );
    String id = run( "ended", 2000 );
    run( "after", 5 );
    // a line too long for any page
    new LogChannel( LoggingRegistry.getInstance().getLoggingObject( id ) ).logBasic( "x".repeat( 9000 ) );
    run( "later", 3 );
    RunLogFile file = RunLogFile.write( tmp.getRoot().toPath(), "f", buffer(), id, null, 0 );
    for ( int max : new int[] { 300, 5000, 64 * 1024, RunLogReader.MAX_BYTES } ) {
      RunLogReader reader = new RunLogReader( buffer(), max );
      assertSame( reader.read( id, null, 0 ), file.read( 0, max ) );
      int from = 1;
      int pages = 0;
      while ( true ) {
        RunLogReader.Page want = reader.read( id, null, from );
        RunLogReader.Page got = file.read( from, max );
        assertSame( want, got );
        pages++;
        if ( !want.more() || want.nextLine() <= from ) {
          break;
        }
        from = want.nextLine();
      }
      assertTrue( max + ": " + pages, pages >= 1 );
      int middle = buffer().getLastBufferLineNr() / 2;
      assertSame( reader.read( id, null, middle ), file.read( middle, max ) );
      int past = buffer().getLastBufferLineNr() + 10;
      assertSame( reader.read( id, null, past ), file.read( past, max ) );
    }
  }

  private static void assertSame( RunLogReader.Page want, RunLogReader.Page got ) {
    assertEquals( want.text(), got.text() );
    assertEquals( want.nextLine(), got.nextLine() );
    assertEquals( want.truncated(), got.truncated() );
    assertEquals( want.more(), got.more() );
  }

  @Test
  public void filesGoAfterTheirTimeWhenTheRunStartsAgainAndOldestFirstWhenThereAreTooMany() throws Exception {
    EndedRuns store = store( 1L << 30 );
    ended.add( ended( "a", run( "a", 50 ), clock.get() ) );
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );
    long oneFile = store.fileBytes();
    assertEquals( 2, files( tmp.getRoot().toPath() ) ); // the text and its index

    going.add( EndedRuns.key( "trans", "a" ) );
    ended.clear();
    store.sweep( carte, false );
    assertNull( "started again: the old log goes", store.file( "trans", "a" ) );
    assertEquals( 0, files( tmp.getRoot().toPath() ) );
    going.clear();

    store = store( oneFile * 2 + oneFile / 2 );
    for ( String c : new String[] { "b", "c", "d" } ) {
      ended.add( ended( c, run( c, 50 ), clock.get() ) );
      clock.addAndGet( EndedRuns.SETTLE_MS );
      store.sweep( carte, false );
    }
    store.sweep( carte, false ); // b is still in Carte: its log isn't written again, now that its lines are gone
    assertNull( "the oldest went to make room", store.file( "trans", "b" ) );
    assertEquals( 2, store.fileCount() );
    assertNotNull( store.file( "trans", "c" ) );
    assertNotNull( store.file( "trans", "d" ) );

    clock.addAndGet( KEEP );
    store.sweep( carte, false );
    assertEquals( 0, store.fileCount() );
    assertEquals( 0, files( tmp.getRoot().toPath() ) );
  }

  /**
   * Live: a worker with four slots ended 1,000 short runs in two minutes. Moved one at a time, the sweep fell behind and
   * the buffer let go of 754 runs' lines before they were copied. Many runs ended together are moved in one pass now.
   */
  @Test
  public void manyRunsEndedTogetherAreAllMovedWhole() {
    EndedRuns store = store( 1L << 30 );
    String neighbour = run( "neighbour", 10 );
    List<String> ids = new ArrayList<>();
    for ( int i = 0; i < EndedRuns.BATCH + 50; i++ ) {
      String id = run( "many-" + i, 6 );
      ids.add( id );
      ended.add( ended( "m" + i, id, clock.get() ) );
    }
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );
    for ( int i = 0; i < ids.size(); i++ ) {
      assertEquals( "run " + i, 6, store.file( "trans", "m" + i ).lines() );
      assertEquals( 0, linesInBuffer( ids.get( i ) ) );
    }
    assertEquals( 10, linesInBuffer( neighbour ) );
  }

  /**
   * Live: at about 60 runs a second, Kettle's registry purge dropped the entries of ended runs before their logs were
   * moved, and 729 of 1,000 files were empty. The channels noted at the run's end still find its lines.
   */
  @Test
  public void theChannelsNotedAtTheEndFindTheLinesAfterTheRegistryPurgedThem() {
    EndedRuns store = store( 1L << 30 );
    String id = run( "purged", 20 );
    List<String> noted = List.copyOf( LoggingRegistry.getInstance().getLogChannelChildren( id ) );
    LoggingRegistry.getInstance().removeIncludingChildren( id ); // what the purge does
    ended.add( ended( "p", id, noted, clock.get() ) );
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );
    assertEquals( 20, store.file( "trans", "p" ).lines() );
    int left = 0;
    for ( java.util.Iterator<org.pentaho.di.core.logging.BufferLine> it = buffer().getBufferIterator(); it.hasNext(); ) {
      left += String.valueOf( it.next().getEvent().getMessage() ).contains( "purged line" ) ? 1 : 0;
    }
    assertEquals( "its lines left the buffer too", 0, left );
  }

  @Test
  public void releasingNowWaitsNeitherForTheSettleNorTheGraceTime() {
    EndedRuns store = store( 1L << 30 );
    String id = run( "x", 20 );
    ended.add( ended( "x", id, clock.get() ) );
    assertEquals( 1, store.sweep( carte, true ) );
    assertEquals( 1, removed.get() );
    assertEquals( 0, linesInBuffer( id ) );
    assertNotNull( store.file( "trans", "x" ) );
  }

  @Test
  public void aLogThatCantBeWrittenStaysInTheBufferAndTheRunStaysInCarte() throws Exception {
    EndedRuns store = new EndedRuns( tmp.getRoot().toPath().resolve( "missing" ), buffer(), new LogChannel( "test" ),
      clock::get, GRACE, KEEP, 1L << 30 );
    String id = run( "y", 20 );
    ended.add( ended( "y", id, clock.get() ) );
    clock.addAndGet( GRACE + EndedRuns.SETTLE_MS );
    assertEquals( 0, store.sweep( carte, false ) );
    assertEquals( 20, linesInBuffer( id ) );
    assertEquals( 0, removed.get() );
    // a restart takes it anyway, as Carte's purge would
    assertEquals( 1, store.sweep( carte, true ) );
    assertEquals( 0, linesInBuffer( id ) );
  }

  @Test
  public void aRunStartedAgainAndEndedAgainGetsANewFile() throws Exception {
    EndedRuns store = store( 1L << 30 );
    String id = run( "z", 10 );
    ended.add( ended( "z", id, clock.get() ) );
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );
    assertEquals( 10, store.file( "trans", "z" ).lines() );

    String again = run( "z2", 30 );
    ended.clear();
    ended.add( ended( "z", again, clock.get() ) );
    clock.addAndGet( EndedRuns.SETTLE_MS );
    store.sweep( carte, false );
    assertEquals( 30, store.file( "trans", "z" ).lines() );
    assertEquals( 2, files( tmp.getRoot().toPath() ) );
  }

  @Test
  public void startingDeletesTheWorkersOldFilesOnly() throws Exception {
    System.setProperty( "KETTLE_HOME", tmp.getRoot().getAbsolutePath() );
    try {
      Path mine = EndedRuns.folder( "worker-1" );
      Path other = EndedRuns.folder( "worker-2" );
      Files.createDirectories( mine );
      Files.createDirectories( other );
      Files.writeString( mine.resolve( "old.log" ), "old" );
      Files.writeString( other.resolve( "theirs.log" ), "theirs" );
      EndedRuns.start( new LogChannel( "test" ), "worker-1", name -> null,
        new org.pentaho.di.www.TransformationMap(), new org.pentaho.di.www.JobMap() );
      assertNotNull( EndedRuns.running() );
      assertEquals( 0, files( mine ) );
      assertTrue( Files.exists( other.resolve( "theirs.log" ) ) );

      EndedRuns.start( new LogChannel( "test" ), "worker-1", name -> EndedRuns.HOURS_SETTING.equals( name ) ? "0" : null,
        new org.pentaho.di.www.TransformationMap(), new org.pentaho.di.www.JobMap() );
      assertNull( "0 hours turns it off", EndedRuns.running() );
    } finally {
      EndedRuns.stop();
      System.clearProperty( "KETTLE_HOME" );
    }
  }

  @Test
  public void aRunIdCanHoldAnyCharacter() {
    String n = EndedRuns.name( EndedRuns.key( "job", "../../etc/passwd" ) );
    assertTrue( n, n.matches( "[0-9a-f]{32}" ) );
    assertFalse( n.equals( EndedRuns.name( EndedRuns.key( "trans", "../../etc/passwd" ) ) ) );
  }
}
