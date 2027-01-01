/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogLayout;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;

/** Paging through a run's log in the buffer all runs share (CWDI-230). */
public class RunLogReaderTest {

  private static final long T0 = 1_765_500_000_000L;
  private static final Date STARTED = new Date( T0 );

  private LoggingBuffer buffer = buffer( 0 );

  private static LoggingBuffer buffer( int size ) {
    LoggingBuffer b = new LoggingBuffer( size );
    b.setLayout( new KettleLogLayout( false ) );
    return b;
  }

  /** Adds a line and returns its number. */
  private int log( String channel, String message, long at ) {
    buffer.doAppend( new KettleLoggingEvent( new LogMessage( message, channel, LogLevel.BASIC ), at, LogLevel.BASIC ) );
    return buffer.getLastBufferLineNr();
  }

  private RunLogReader.Page read( int fromLine, int maxBytes ) {
    return new RunLogReader( buffer, maxBytes ).read( "run", STARTED, fromLine );
  }

  private static int count( String text ) {
    return (int) text.lines().count();
  }

  /** CWDI-650: lines the run's own cap took out are missing, though the buffer reaches back before the run. */
  @Test
  public void saysLinesAreMissingWhenTheRunsOwnCapTookThem() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String run = registry.registerLoggingSource(
      new SimpleLoggingObject( "capped run " + System.nanoTime(), LoggingObjectType.JOB, null ) );
    try {
      buffer.setMaxNrLinesPerRun( 10 );
      log( "other", "before", T0 - 1 );
      int firstOfRun = log( run, "line 0", T0 );
      for ( int i = 1; i < 20; i++ ) {
        log( run, "line " + i, T0 );
      }
      RunLogReader reader = new RunLogReader( buffer, 100_000 );
      RunLogReader.Page end = reader.read( run, STARTED, 0 );
      assertEquals( 10, count( end.text() ) );
      assertTrue( end.text().endsWith( "line 19\n" ) );
      assertTrue( "lines 0-9 are gone", end.truncated() );

      RunLogReader.Page fromStart = reader.read( run, STARTED, firstOfRun );
      assertEquals( 10, count( fromStart.text() ) );
      assertTrue( fromStart.truncated() );
    } finally {
      registry.removeIncludingChildren( run );
    }
  }

  @Test
  public void returnsOnlyTheRunsOwnLinesAndContinuesWhereItStopped() {
    log( "other", "before", T0 - 1 );
    log( "run", "one", T0 );
    log( "other", "secret of another run", T0 );
    int last = log( "run", "two", T0 );

    RunLogReader.Page p = read( 0, 1000 );
    assertEquals( 2, count( p.text() ) );
    assertTrue( p.text(), p.text().contains( "one" ) && p.text().endsWith( "two\n" ) );
    assertFalse( p.text(), p.text().contains( "secret" ) );
    assertEquals( last + 1, p.nextLine() );
    assertFalse( p.truncated() );
    assertFalse( p.more() );

    assertEquals( "", read( p.nextLine(), 1000 ).text() );
    log( "run", "three", T0 );
    RunLogReader.Page next = read( p.nextLine(), 1000 );
    assertEquals( 1, count( next.text() ) );
    assertTrue( next.text().contains( "three" ) );
    assertFalse( next.truncated() );
  }

  @Test
  public void theFirstPageIsTheEndOfALongLog() {
    log( "other", "before", T0 - 1 );
    for ( int i = 0; i < 2000; i++ ) {
      log( "run", String.format( "line %04d", i ), T0 );
    }
    RunLogReader.Page p = read( 0, 5000 );
    assertTrue( p.text().getBytes( StandardCharsets.UTF_8 ).length <= 5000 );
    assertTrue( p.text().endsWith( "line 1999\n" ) );
    assertFalse( p.text().contains( "line 0000" ) );
    assertTrue( p.truncated() );
    assertEquals( buffer.getLastBufferLineNr() + 1, p.nextLine() );
  }

  @Test
  public void readingForwardInFullPagesSkipsAndRepeatsNothing() {
    log( "other", "before", T0 - 1 );
    int from = buffer.getLastBufferLineNr() + 1;
    StringBuilder expected = new StringBuilder();
    for ( int i = 0; i < 1700; i++ ) {
      log( "run", String.format( "line %04d", i ), T0 );
      log( "other", "noise", T0 );
      expected.append( String.format( "line %04d\n", i ) );
    }
    StringBuilder seen = new StringBuilder();
    int pages = 0;
    RunLogReader.Page p;
    do {
      p = read( from, 3000 );
      assertTrue( p.text().getBytes( StandardCharsets.UTF_8 ).length <= 3000 );
      assertFalse( p.truncated() );
      p.text().lines().forEach( l -> seen.append( l.substring( l.indexOf( "line " ) ) ).append( '\n' ) );
      from = p.nextLine();
    } while ( p.more() && ++pages < 100 );
    assertTrue( "it took several pages", pages > 3 );
    assertEquals( expected.toString(), seen.toString() );
    assertEquals( buffer.getLastBufferLineNr() + 1, from );
  }

  @Test
  public void saysWhenLinesHaveLeftTheBuffer() {
    buffer = buffer( 10 );
    int start = log( "run", "line 0", T0 );
    for ( int i = 1; i < 30; i++ ) {
      log( "run", "line " + i, T0 );
    }
    assertTrue( "the end of the log", read( 0, 10_000 ).truncated() );
    RunLogReader.Page p = read( start, 10_000 );
    assertTrue( "continuing at a line that is gone", p.truncated() );
    assertEquals( 10, count( p.text() ) );
    assertFalse( read( p.nextLine(), 10_000 ).truncated() );
  }

  @Test
  public void aLineTooLongForAPageIsCutAndTheReaderGetsPastIt() {
    int huge = log( "run", "\u20ac".repeat( 5000 ), T0 );
    log( "run", "after", T0 );

    RunLogReader.Page p = read( huge, 1000 );
    assertTrue( p.text().endsWith( RunLogReader.CUT + "\n" ) );
    assertTrue( p.text().getBytes( StandardCharsets.UTF_8 ).length <= 1000 );
    assertTrue( p.truncated() );
    assertTrue( p.more() );
    assertTrue( read( p.nextLine(), 1000 ).text().endsWith( "after\n" ) );
  }

  @Test
  public void anEmptyBufferIsNotPresentedAsTheWholeLog() {
    RunLogReader.Page p = read( 0, 1000 );
    assertEquals( "", p.text() );
    assertEquals( 0, p.nextLine() );
    assertTrue( p.truncated() );
  }
}
