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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AsyncAppender;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.AppenderRef;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/** A fake driver writes a run's password through each way around Kettle's log (CWDI-386): it never gets out. */
public class OutputMasksTest {

  private static final String SECRET = "pa$$w&rd-for-tests";
  private static final String RUN = "output-masks-test";

  private PrintStream out;
  private PrintStream err;
  private ByteArrayOutputStream console;
  private ByteArrayOutputStream errors;

  @BeforeClass
  public static void kettle() throws Exception {
    org.pentaho.di.core.KettleClientEnvironment.init(); // for the encoded form of a password
  }

  @Before
  public void setUp() {
    out = System.out;
    err = System.err;
    console = new ByteArrayOutputStream();
    errors = new ByteArrayOutputStream();
    System.setOut( new PrintStream( console, true, StandardCharsets.UTF_8 ) );
    System.setErr( new PrintStream( errors, true, StandardCharsets.UTF_8 ) );
    OutputMasks.install();
    RunMasks.add( RUN, List.of( SECRET ) );
  }

  @After
  public void tearDown() {
    RunMasks.remove( RUN );
    System.setOut( out );
    System.setErr( err );
  }

  private static String text( ByteArrayOutputStream b ) {
    return b.toString( StandardCharsets.UTF_8 );
  }

  // ---- the console

  @Test
  public void theConsoleNeverShowsIt() {
    System.out.println( "connecting with password=" + SECRET );
    System.err.println( "login failed for " + SECRET );
    System.out.printf( "%s%n", SECRET );
    assertFalse( text( console ), text( console ).contains( SECRET ) );
    assertFalse( text( errors ), text( errors ).contains( SECRET ) );
    assertTrue( text( console ).contains( "password=***" ) );
    assertTrue( text( errors ).contains( "login failed for ***" ) );
  }

  @Test
  public void notEvenWrittenInPieces() {
    System.out.print( "password=" );
    System.out.print( SECRET.substring( 0, 4 ) );
    System.out.write( SECRET.substring( 4, 6 ).getBytes( StandardCharsets.UTF_8 ), 0, 2 );
    System.out.println( SECRET.substring( 6 ) );
    assertEquals( "password=***" + System.lineSeparator(), text( console ) );
  }

  @Test
  public void aLineStillHeldBackWhenTheRunEndsGoesOutMasked() {
    System.out.print( "last words " + SECRET );
    assertEquals( "", text( console ) );
    RunMasks.remove( RUN );
    assertEquals( "last words ***", text( console ) );
  }

  @Test
  public void withNoRunGoingTheConsoleIsUntouched() {
    RunMasks.remove( RUN );
    System.out.print( "no newline " + SECRET );
    assertEquals( "no newline " + SECRET, text( console ) );
  }

  @Test
  public void anotherConsoleSetDuringTheRunIsMaskedFromTheNextRun() {
    ByteArrayOutputStream later = new ByteArrayOutputStream();
    System.setOut( new PrintStream( later, true, StandardCharsets.UTF_8 ) );
    RunMasks.add( RUN + "-2", List.of( "other" ) );
    try {
      System.out.println( SECRET );
      assertEquals( "***" + System.lineSeparator(), text( later ) );
    } finally {
      RunMasks.remove( RUN + "-2" );
    }
  }

  // ---- java.util.logging

  @Test
  public void javaLoggingNeverShowsIt() {
    Logger driver = Logger.getLogger( "fake.driver.jul" );
    driver.setUseParentHandlers( false );
    ByteArrayOutputStream file = new ByteArrayOutputStream();
    StreamHandler handler = new StreamHandler( file, new SimpleFormatter() );
    driver.addHandler( handler );
    try {
      RunMasks.add( RUN + "-2", List.of( "other" ) ); // a handler added after the hooks went in is found at the next run
      driver.log( Level.INFO, "connecting with password {0}", SECRET );
      driver.log( Level.SEVERE, "login failed", new SQLException( "password " + SECRET + " is wrong",
        new IllegalStateException( "cause has " + SECRET ) ) );
      handler.flush();
      String logged = text( file );
      assertFalse( logged, logged.contains( SECRET ) );
      assertTrue( logged, logged.contains( "connecting with password ***" ) );
      assertTrue( logged, logged.contains( "java.sql.SQLException: password *** is wrong" ) );
      assertTrue( logged, logged.contains( "cause has ***" ) );
      assertTrue( "the stack is kept", logged.contains( "OutputMasksTest.javaLoggingNeverShowsIt" ) );
    } finally {
      RunMasks.remove( RUN + "-2" );
      driver.removeHandler( handler );
    }
  }

  @Test
  public void aJavaLoggingRecordThatCantBeCheckedIsWithheld() {
    LogRecord r = new LogRecord( Level.SEVERE, "about to fail" );
    r.setThrown( new RuntimeException() {
      @Override
      public String toString() {
        throw new IllegalStateException( "broken" );
      }
    } );
    OutputMasks.JavaLoggingMask.mask( r );
    assertEquals( OutputMasks.WITHHELD, r.getMessage() );
    assertEquals( null, r.getThrown() );
  }

  // ---- log4j

  @Test
  public void log4jNeverShowsIt() throws Exception {
    LoggerContext context = (LoggerContext) LogManager.getContext( false );
    Configuration config = context.getConfiguration();
    StringWriter direct = new StringWriter();
    StringWriter queued = new StringWriter();
    PatternLayout layout = PatternLayout.newBuilder().withPattern( "%m%n%ex" ).build();
    WriterAppender w1 = WriterAppender.createAppender( layout, null, direct, "fake-direct", false, true );
    WriterAppender w2 = WriterAppender.createAppender( layout, null, queued, "fake-queued", false, true );
    w1.start();
    w2.start();
    config.addAppender( w1 );
    config.addAppender( w2 );
    AsyncAppender async = AsyncAppender.newBuilder().setName( "fake-async" ).setConfiguration( config ).setBlocking( true )
      .setAppenderRefs( new AppenderRef[] { AppenderRef.createAppenderRef( "fake-queued", null, null ) } ).build();
    async.start();
    config.addAppender( async );
    LoggerConfig logger = new LoggerConfig( "fake.driver.log4j", org.apache.logging.log4j.Level.INFO, false );
    logger.addAppender( w1, null, null );
    logger.addAppender( async, null, null );
    config.addLogger( "fake.driver.log4j", logger );
    context.updateLoggers();
    try {
      RunMasks.add( RUN + "-2", List.of( "other" ) ); // a new configuration is found at the next run
      org.apache.logging.log4j.Logger driver = LogManager.getLogger( "fake.driver.log4j" );
      driver.info( "connecting with password {}", SECRET );
      driver.error( "login failed", new SQLException( "password " + SECRET + " is wrong" ) );
      async.stop(); // what is queued is written
      for ( String logged : List.of( direct.toString(), queued.toString() ) ) {
        assertFalse( logged, logged.contains( SECRET ) );
        assertTrue( logged, logged.contains( "connecting with password ***" ) );
        assertTrue( logged, logged.contains( "password *** is wrong" ) );
      }
    } finally {
      RunMasks.remove( RUN + "-2" );
      config.removeLogger( "fake.driver.log4j" );
      context.updateLoggers();
    }
  }

  @Test
  public void aLog4jEventThatCantBeCheckedIsWithheld() {
    org.apache.logging.log4j.core.LogEvent e = org.apache.logging.log4j.core.impl.Log4jLogEvent.newBuilder()
      .setLoggerName( "x" ).setLevel( org.apache.logging.log4j.Level.ERROR )
      .setMessage( new org.apache.logging.log4j.message.SimpleMessage( "about to fail" ) )
      .setThrown( new RuntimeException() {
        @Override
        public String toString() {
          throw new IllegalStateException( "broken" );
        }
      } ).build();
    org.apache.logging.log4j.core.LogEvent masked = OutputMasks.Log4jMask.masked( e );
    assertEquals( OutputMasks.WITHHELD, masked.getMessage().getFormattedMessage() );
    assertEquals( null, masked.getThrown() );
  }
}
