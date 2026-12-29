// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.www;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Matchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.junit.Before;
import org.junit.BeforeClass;
import org.pentaho.di.core.logging.KettleLogStore;
import org.junit.Test;

public class StopCarteServletTest {

  /** Records tasks instead of running them, and remembers what had been written when the first one arrived. */
  private static class RecordingExecutor extends StopCarteServlet.DelayedExecutor {
    final List<Runnable> tasks = new ArrayList<Runnable>();
    final List<Long> delays = new ArrayList<Long>();
    final StringWriter writer;
    String writtenAtExecute;

    RecordingExecutor( StringWriter writer ) {
      this.writer = writer;
    }

    @Override
    public void execute( Runnable runnable, long delay ) {
      if ( tasks.isEmpty() ) {
        writtenAtExecute = writer.toString();
      }
      tasks.add( runnable );
      delays.add( delay );
    }
  }

  private StringWriter out;
  private HttpServletRequest request;
  private HttpServletResponse response;
  private RecordingExecutor executor;
  private StopCarteServlet servlet;

  @BeforeClass
  public static void initLogging() {
    KettleLogStore.init();
  }

  @Before
  public void setUp() throws Exception {
    out = new StringWriter();
    request = mock( HttpServletRequest.class );
    response = mock( HttpServletResponse.class );
    when( request.getContextPath() ).thenReturn( StopCarteServlet.CONTEXT_PATH );
    when( response.getWriter() ).thenReturn( new PrintWriter( out ) );
    executor = new RecordingExecutor( out );
    servlet = new StopCarteServlet( executor );
    servlet.setJettyMode( true );
  }

  @Test
  public void htmlAnswerContainsShuttingDown() throws Exception {
    servlet.doGet( request, response );
    assertTrue( out.toString(), out.toString().contains( "Shutting Down" ) );
    assertTrue( out.toString().contains( "<TITLE>Shutdown carte request</TITLE>" ) );
    verify( response ).setStatus( HttpServletResponse.SC_OK );
    assertEquals( 1, executor.tasks.size() );
  }

  @Test
  public void xmlAnswerContainsShuttingDown() throws Exception {
    when( request.getParameter( "xml" ) ).thenReturn( "Y" );
    servlet.doGet( request, response );
    assertTrue( out.toString(), out.toString().contains( "Shutting Down" ) );
    assertTrue( out.toString().contains( "<result>OK</result>" ) );
    verify( response ).setContentType( "text/xml" );
    assertEquals( 1, executor.tasks.size() );
  }

  @Test
  public void jsonAnswerContainsShuttingDown() throws Exception {
    when( request.getParameter( "json" ) ).thenReturn( "Y" );
    servlet.doGet( request, response );
    assertTrue( out.toString(), out.toString().contains( "Shutting Down" ) );
    assertTrue( out.toString().contains( "\"request_accepted\":true" ) );
    verify( response ).setContentType( "application/json" );
    assertEquals( 1, executor.tasks.size() );
  }

  @Test
  public void otherPathDoesNothing() throws Exception {
    when( request.getContextPath() ).thenReturn( "/kettle/status" );
    servlet.doGet( request, response );
    assertEquals( "", out.toString() );
    assertTrue( executor.tasks.isEmpty() );
  }

  @Test
  public void executorIsCalledAfterAnswerIsWritten() throws Exception {
    servlet.doGet( request, response );
    assertTrue( executor.writtenAtExecute, executor.writtenAtExecute.contains( "Shutting Down" ) );
    assertEquals( 1000L, (long) executor.delays.get( 0 ) );
  }

  @Test
  public void stopTaskWithoutCarteDoesNotExit() {
    final int[] exits = { 0 };
    StopCarteServlet s = new StopCarteServlet( executor ) {
      @Override
      void exit( int status ) {
        exits[ 0 ]++;
      }
    };
    CarteSingleton.setCarte( null );
    s.createStopTask().run();
    assertEquals( 0, exits[ 0 ] );
  }

  @Test
  public void contextPathServiceAndDescription() {
    assertEquals( StopCarteServlet.CONTEXT_PATH, servlet.getContextPath() );
    assertEquals( "Shutdown carte request", servlet.toString() );
    assertEquals( "/kettle/stopCarte (Shutdown carte request)", servlet.getService() );
  }

  @Test
  public void delayedExecutorRunsOnceOnDaemonThread() throws Exception {
    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch( 1 );
    final boolean[] daemon = new boolean[ 1 ];
    new StopCarteServlet.DelayedExecutor().execute( new Runnable() {
      public void run() {
        daemon[ 0 ] = Thread.currentThread().isDaemon();
        latch.countDown();
      }
    }, 10L );
    assertTrue( latch.await( 5, java.util.concurrent.TimeUnit.SECONDS ) );
    assertTrue( daemon[ 0 ] );
  }
}
