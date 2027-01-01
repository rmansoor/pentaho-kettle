/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/



package org.pentaho.di.core.logging;


import org.junit.Assert;

import org.junit.Test;
import org.pentaho.di.core.Const;

import java.util.Iterator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

public class LoggingBufferTest {

  @Test
  public void testRaceCondition() throws Exception {

    final int eventCount = 100;

    final LoggingBuffer buf = new LoggingBuffer( 200 );

    final AtomicBoolean done = new AtomicBoolean( false );

    final KettleLoggingEventListener lsnr = new KettleLoggingEventListener() {
      @Override public void eventAdded( KettleLoggingEvent event ) {
        //stub
      }
    };

    final KettleLoggingEvent event = new KettleLoggingEvent();

    final CountDownLatch latch = new CountDownLatch( 1 );

    Thread.UncaughtExceptionHandler errorHandler = new Thread.UncaughtExceptionHandler() {
      @Override public void uncaughtException( Thread t, Throwable e ) {
        e.printStackTrace();
      }
    };

    Thread addListeners = new Thread( new Runnable() {
      @Override public void run() {
        try {
          while ( !done.get() ) {
            buf.addLoggingEventListener( lsnr );
          }
        } finally {
          latch.countDown();
        }
      }
    }, "Add Listeners Thread" ) {

    };

    Thread addEvents = new Thread( new Runnable() {
      @Override public void run() {
        try {
          for ( int i = 0; i < eventCount; i++ ) {
            buf.addLogggingEvent( event );
          }
          done.set( true );
        } finally {
          latch.countDown();
        }
      }
    }, "Add Events Thread" ) {

    };

    // add error handlers to pass exceptions outside the thread
    addListeners.setUncaughtExceptionHandler( errorHandler );
    addEvents.setUncaughtExceptionHandler( errorHandler );

    // start
    addListeners.start();
    addEvents.start();

    // wait both
    latch.await();

    // check
    Assert.assertEquals( "Failed", true, done.get() );

  }

  @Test
  public void testBufferSizeRestrictions() {
    final LoggingBuffer buff = new LoggingBuffer( 10 );

    Assert.assertEquals( 10, buff.getMaxNrLines() );
    Assert.assertEquals( 0, buff.getLastBufferLineNr() );
    Assert.assertEquals( 0, buff.getNrLines() );

    // Load 20 records.  Only last 10 should be kept
    LogMessage message = null;
    for ( int i = 1; i <= 20; i++ ) {
      message = new LogMessage( "Test #" + i + Const.CR + "Hello World!", String.valueOf( i ), LogLevel.DETAILED );
      buff.addLogggingEvent(
        new KettleLoggingEvent( message, Long.valueOf( i ), LogLevel.DETAILED ) );
    }
    Assert.assertEquals( 10, buff.getNrLines() );

    // Check remaining records, confirm that they are the proper records
    int i = 11;
    Iterator<BufferLine> it = buff.getBufferIterator();
    Assert.assertNotNull( it );
    while ( it.hasNext() ) {
      BufferLine bl = it.next();
      Assert.assertNotNull( bl.getEvent() );
      Assert.assertEquals( "Test #" + i + Const.CR + "Hello World!", ( (LogMessage) bl.getEvent().getMessage() ).getMessage() );
      Assert.assertEquals( Long.valueOf( i ).longValue(), bl.getEvent().getTimeStamp() );
      Assert.assertEquals( LogLevel.DETAILED, bl.getEvent().getLevel() );
      i++;
    }
    Assert.assertEquals( i, 21 ); // Confirm that only 10 lines were iterated over

    Assert.assertEquals( 0, buff.getBufferLinesBefore( 10L ).size() );
    Assert.assertEquals( 5, buff.getBufferLinesBefore( 16L ).size() );
    Assert.assertEquals( 10, buff.getBufferLinesBefore( System.currentTimeMillis() ).size() );

    buff.clear();
    Assert.assertEquals( 0, buff.getNrLines() );
    it = buff.getBufferIterator();
    Assert.assertNotNull( it );
    while ( it.hasNext() ) {
      Assert.fail( "This should never be reached, as the LogBuffer is empty" );
    }
  }

  @Test
  public void testRemoveBufferLinesBefore() {
    LoggingBuffer loggingBuffer = new LoggingBuffer( 100 );
    for ( int i = 0; i < 40; i++ ) {
      KettleLoggingEvent event = new KettleLoggingEvent();
      event.setMessage( new LogMessage( "test", LogLevel.BASIC ) );
      event.setTimeStamp( i );
      loggingBuffer.addLogggingEvent( event );
    }
    loggingBuffer.removeBufferLinesBefore( 20 );
    Assert.assertEquals( 20, loggingBuffer.size() );
  }

  @Test
  public void testRemoveChannelFromBuffer() {
    String logChannelId = "1";
    String otherLogChannelId = "2";
    LoggingBuffer loggingBuffer = new LoggingBuffer( 20 );
    for ( int i = 0; i < 10; i++ ) {
      KettleLoggingEvent event = new KettleLoggingEvent();
      event.setMessage( new LogMessage( "testWithLogChannelId", logChannelId, LogLevel.BASIC ) );
      event.setTimeStamp( i );
      loggingBuffer.addLogggingEvent( event );
    }
    for ( int i = 10; i < 17; i++ ) {
      KettleLoggingEvent event = new KettleLoggingEvent();
      event.setMessage( new LogMessage( "testWithNoLogChannelId",  LogLevel.BASIC ) );
      event.setTimeStamp( i );
      loggingBuffer.addLogggingEvent( event );
    }
    for ( int i = 17; i < 20; i++ ) {
      KettleLoggingEvent event = new KettleLoggingEvent();
      event.setMessage( new LogMessage( "testWithOtherLogChannelId", otherLogChannelId, LogLevel.BASIC ) );
      event.setTimeStamp( i );
      loggingBuffer.addLogggingEvent( event );
    }
    loggingBuffer.removeChannelFromBuffer( logChannelId );
    Assert.assertEquals( 10, loggingBuffer.size() );
  }

  @Test
  public void filterChangesWhatIsStoredAndWhatListenersGet() {
    // Only events with a LogMessage are stored, as Kettle's own are.
    LoggingBuffer loggingBuffer = new LoggingBuffer( 10 );
    StringBuilder heard = new StringBuilder();
    loggingBuffer.addLoggingEventListener( e -> heard.append( ( (LogMessage) e.getMessage() ).getMessage() ) );
    loggingBuffer.setFilter( e -> {
      e.setMessage( new LogMessage( "changed", "channel", LogLevel.BASIC ) );
      return e;
    } );
    loggingBuffer.addLogggingEvent( new KettleLoggingEvent( new LogMessage( "first", "channel", LogLevel.BASIC ), 0L,
      LogLevel.BASIC ) );
    Assert.assertNotNull( loggingBuffer.getFilter() );
    loggingBuffer.setFilter( null );
    Assert.assertNull( loggingBuffer.getFilter() );
    loggingBuffer.addLogggingEvent( new KettleLoggingEvent( new LogMessage( "second", "channel", LogLevel.BASIC ), 0L,
      LogLevel.BASIC ) );
    Assert.assertEquals( "changedsecond", heard.toString() );
    java.util.Iterator<BufferLine> lines = loggingBuffer.getBufferIterator();
    Assert.assertEquals( "changed", ( (LogMessage) lines.next().getEvent().getMessage() ).getMessage() );
    Assert.assertEquals( "second", ( (LogMessage) lines.next().getEvent().getMessage() ).getMessage() );
    Assert.assertFalse( lines.hasNext() );
  }

  /** [helix] CWDI-657: a listener hears of the lines dropped for size or age, in order, and not of those taken out. */
  @Test
  public void aDropListenerHearsOfLinesDroppedForSizeOrAgeOnly() {
    LoggingBuffer buffer = new LoggingBuffer( 3 );
    java.util.List<Integer> dropped = new java.util.ArrayList<>();
    buffer.setDropListener( line -> dropped.add( line.getNr() ) );
    int first = 0;
    for ( int i = 0; i < 5; i++ ) {
      buffer.addLogggingEvent( new KettleLoggingEvent( new LogMessage( "line " + i, "ch-" + ( i % 2 ), LogLevel.BASIC ),
        i, LogLevel.BASIC ) );
      if ( i == 0 ) {
        first = buffer.getLastBufferLineNr();
      }
    }
    Assert.assertEquals( java.util.List.of( first, first + 1 ), dropped );

    buffer.removeChannelFromBuffer( "ch-1" );
    Assert.assertEquals( "taken out on purpose: not dropped", 2, dropped.size() );

    buffer.removeBufferLinesBefore( Long.MAX_VALUE );
    Assert.assertEquals( java.util.List.of( first, first + 1, first + 2, first + 4 ), dropped );

    buffer.setDropListener( line -> {
      throw new IllegalStateException( "a listener never breaks logging" );
    } );
    for ( int i = 0; i < 5; i++ ) {
      buffer.addLogggingEvent( new KettleLoggingEvent( new LogMessage( "more " + i, "ch", LogLevel.BASIC ), i,
        LogLevel.BASIC ) );
    }
    Assert.assertEquals( 3, buffer.size() );
  }

  /** CWDI-651: a listener learns the number the buffer gave the line, so it can tell the lines of a run apart. */
  @Test
  public void listenersSeeTheLinesNumberInTheBuffer() {
    LoggingBuffer buf = new LoggingBuffer( 10 );
    java.util.List<Integer> heard = new java.util.ArrayList<>();
    buf.addLoggingEventListener( e -> heard.add( e.getBufferLineNr() ) );
    KettleLoggingEvent first = new KettleLoggingEvent( new LogMessage( "one", "ch", LogLevel.BASIC ), 0L, LogLevel.BASIC );
    KettleLoggingEvent second = new KettleLoggingEvent( new LogMessage( "two", "ch", LogLevel.BASIC ), 0L, LogLevel.BASIC );
    KettleLoggingEvent notKept = new KettleLoggingEvent( "not a log message", 0L, LogLevel.BASIC );
    buf.addLogggingEvent( first );
    buf.addLogggingEvent( second );
    buf.addLogggingEvent( notKept );
    Iterator<BufferLine> lines = buf.getBufferIterator();
    Assert.assertEquals( lines.next().getNr(), heard.get( 0 ).intValue() );
    Assert.assertEquals( lines.next().getNr(), heard.get( 1 ).intValue() );
    Assert.assertEquals( "a line the buffer didn't keep has no number", 0, heard.get( 2 ).intValue() );
  }
}
