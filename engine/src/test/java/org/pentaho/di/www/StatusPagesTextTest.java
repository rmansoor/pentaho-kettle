/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2002-2021 by Hitachi Vantara : http://www.pentaho.com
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

package org.pentaho.di.www;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.gui.Point;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.row.RowMeta;
import org.pentaho.di.core.row.value.ValueMetaString;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.repository.RepositoryMeta;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStepData.StepExecutionStatus;
import org.pentaho.di.trans.step.RowListener;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.www.cache.CarteStatusCache;
import org.w3c.dom.Document;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Names, values and messages are text on every page that Carte writes: never markup, and never escaped twice. */
public class StatusPagesTextTest {
  private static final String NAME = "Größe < 5 & <b id=\"x\">fett</b>";
  private static final String AS_HTML = "Größe &lt; 5 &amp; &lt;b id=&#34;x&#34;&gt;fett&lt;/b&gt;";
  private static final String ID = "0f1e-2d3c";

  private final TransformationMap transMap = mock( TransformationMap.class );
  private final JobMap jobMap = mock( JobMap.class );
  private final HttpServletRequest request = mock( HttpServletRequest.class );
  private final HttpServletResponse response = mock( HttpServletResponse.class );
  private final StringWriter written = new StringWriter();
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final Trans trans = mock( Trans.class );
  private final Job job = mock( Job.class );

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  @Before
  public void answers() throws Exception {
    LogChannelInterface log = mock( LogChannelInterface.class );
    when( log.getLogChannelId() ).thenReturn( "log" );
    when( response.getWriter() ).thenReturn( new PrintWriter( written ) );
    when( response.getOutputStream() ).thenReturn( new ServletOutputStream() {
      @Override public void write( int b ) {
        bytes.write( b );
      }

      @Override public boolean isReady() {
        return true;
      }

      @Override public void setWriteListener( jakarta.servlet.WriteListener listener ) {
      }
    } );
    TransMeta transMeta = mock( TransMeta.class );
    when( transMeta.getMaximum() ).thenReturn( new Point( 10, 10 ) );
    when( trans.getTransMeta() ).thenReturn( transMeta );
    when( trans.getLogChannel() ).thenReturn( log );
    when( trans.getLogChannelId() ).thenReturn( "log" );
    when( trans.getStatus() ).thenReturn( "Finished" );
    JobMeta jobMeta = mock( JobMeta.class );
    when( jobMeta.getMaximum() ).thenReturn( new Point( 10, 10 ) );
    when( job.getJobMeta() ).thenReturn( jobMeta );
    when( job.getLogChannel() ).thenReturn( log );
    when( job.getLogChannelId() ).thenReturn( "log" );
    when( job.getStatus() ).thenReturn( "Finished" );
    when( transMap.getTransformation( any( CarteObjectEntry.class ) ) ).thenReturn( trans );
    when( jobMap.getJob( any( CarteObjectEntry.class ) ) ).thenReturn( job );
    parameter( "name", "run" );
    parameter( "id", ID );
  }

  private void parameter( String name, String value ) {
    when( request.getParameter( name ) ).thenReturn( value );
  }

  private String page( BaseHttpServlet servlet, String contextPath ) throws Exception {
    when( request.getContextPath() ).thenReturn( contextPath );
    when( request.getRequestURI() ).thenReturn( contextPath );
    get( servlet );
    return written.toString() + bytes.toString( "UTF-8" );
  }

  /** A GET through the servlet's public entry point (doGet is protected in the Jakarta API). */
  private void get( jakarta.servlet.http.HttpServlet servlet ) throws Exception {
    when( request.getMethod() ).thenReturn( "GET" );
    servlet.service( (jakarta.servlet.ServletRequest) request, (jakarta.servlet.ServletResponse) response );
  }

  private static void assertIsText( String page, int times ) {
    assertFalse( page, page.contains( "<b id=" ) );
    assertFalse( page, page.contains( "&amp;amp;" ) || page.contains( "&amp;lt;" ) );
    assertEquals( page, times, page.split( AS_HTML, -1 ).length - 1 );
  }

  private StepInterface step( String name, boolean running ) {
    StepInterface step = mock( StepInterface.class );
    when( step.getStepname() ).thenReturn( name );
    when( step.isRunning() ).thenReturn( running );
    when( step.getStatus() ).thenReturn( running ? StepExecutionStatus.STATUS_RUNNING : StepExecutionStatus.STATUS_FINISHED );
    return step;
  }

  private void steps( StepInterface... steps ) {
    when( trans.nrSteps() ).thenReturn( steps.length );
    for ( int i = 0; i < steps.length; i++ ) {
      when( trans.getRunThread( i ) ).thenReturn( steps[ i ] );
    }
  }

  @Test
  public void stepNamesOfATransformation() throws Exception {
    steps( step( NAME, false ), step( NAME, true ), step( "Übergröße & Co", false ) );
    String page = page( new GetTransStatusServlet( transMap ), GetTransStatusServlet.CONTEXT_PATH );
    assertIsText( page, 2 );
    assertTrue( page, page.contains( "\">Übergröße &amp; Co</td>" ) );
    // A running step still links to its rows.
    assertTrue( page, page.contains( "&step=Gr%C3%B6%C3%9Fe+%3C+5" ) && page.contains( "\">" + AS_HTML + "</a></td>" ) );
  }

  @Test
  public void theXmlOfATransformationIsAsBefore() throws Exception {
    steps( step( NAME, false ) );
    parameter( "xml", "Y" );
    GetTransStatusServlet servlet = new GetTransStatusServlet( transMap );
    servlet.cache = mock( CarteStatusCache.class );
    Document xml = XMLHandler.loadXMLString( page( servlet, GetTransStatusServlet.CONTEXT_PATH ) );
    assertEquals( NAME, xml.getElementsByTagName( "stepname" ).item( 0 ).getTextContent() );
  }

  @Test
  public void theStatusOfAJob() throws Exception {
    when( job.getStatus() ).thenReturn( NAME );
    assertIsText( page( new GetJobStatusServlet( jobMap ), GetJobStatusServlet.CONTEXT_PATH ), 1 );
  }

  private SlaveServerConfig config() throws Exception {
    SlaveServerConfig config = mock( SlaveServerConfig.class );
    when( config.getFilename() ).thenReturn( NAME );
    RepositoryMeta meta = mock( RepositoryMeta.class );
    org.pentaho.di.repository.Repository repository = mock( org.pentaho.di.repository.Repository.class );
    when( repository.getName() ).thenReturn( NAME );
    when( repository.getRepositoryMeta() ).thenReturn( meta );
    when( config.getRepository() ).thenReturn( repository );
    return config;
  }

  @Test
  public void namesOnTheServersPage() throws Exception {
    SlaveServerConfig config = config();
    when( transMap.getSlaveServerConfig() ).thenReturn( config );
    when( transMap.getTransformationObjects() ).thenReturn( Arrays.asList( new CarteObjectEntry( NAME, ID ) ) );
    when( jobMap.getJobObjects() ).thenReturn( Arrays.asList( new CarteObjectEntry( NAME, ID ) ) );
    // The transformation, the job, the repository and the configuration file.
    assertIsText( page( new GetStatusServlet( transMap, jobMap ), GetStatusServlet.CONTEXT_PATH ), 4 );
  }

  @Test
  public void anErrorOnTheServersPage() throws Exception {
    when( transMap.getTransformationObjects() ).thenReturn( Arrays.asList( new CarteObjectEntry( "run", ID ) ) );
    when( transMap.getTransformation( any( CarteObjectEntry.class ) ) ).thenThrow( new IllegalStateException( NAME ) );
    assertIsText( page( new GetStatusServlet( transMap, jobMap ), GetStatusServlet.CONTEXT_PATH ), 1 );
  }

  private void rowsOf( StepInterface step ) throws Exception {
    when( step.isRunning() ).thenReturn( true );
    when( trans.findBaseSteps( anyString() ) ).thenReturn( Collections.singletonList( step ) );
    RowMeta row = new RowMeta();
    row.addValueMeta( new ValueMetaString( NAME ) );
    row.addValueMeta( new ValueMetaString( "empty" ) );
    doAnswer( call -> {
      ( (RowListener) call.getArguments()[ 0 ] ).rowWrittenEvent( row, new Object[] { NAME, null } );
      return null;
    } ).when( step ).addRowListener( any( RowListener.class ) );
    parameter( "trans", "run" );
    parameter( "step", "Load" );
    parameter( "lines", "1" );
  }

  @Test
  public void fieldsAndRowsOfAStep() throws Exception {
    rowsOf( step( "Load", true ) );
    String page = page( new SniffStepServlet( transMap ), SniffStepServlet.CONTEXT_PATH );
    assertIsText( page, 2 );
    assertTrue( page, page.contains( "<td>null</td>" ) );
  }

  @Test
  public void theXmlOfRowsIsAsBefore() throws Exception {
    rowsOf( step( "Load", true ) );
    parameter( "xml", "Y" );
    Document xml = XMLHandler.loadXMLString( page( new SniffStepServlet( transMap ), SniffStepServlet.CONTEXT_PATH ) );
    assertEquals( NAME, xml.getElementsByTagName( "name" ).item( 0 ).getTextContent() );
  }

  @Test
  public void namesInTheListOfPorts() throws Exception {
    when( transMap.getHostServerSocketPorts( anyString() ) ).thenReturn( Arrays.asList(
      new SocketPortAllocation( 4711, new Date(), NAME, NAME, NAME, NAME, NAME, NAME, NAME, NAME ) ) );
    parameter( ListServerSocketServlet.PARAM_HOSTNAME, "host" );
    when( request.getContextPath() ).thenReturn( ListServerSocketServlet.CONTEXT_PATH );
    get( new ListServerSocketServlet( transMap ) );
    // This page is written in the platform's own character set.
    String page = new String( bytes.toByteArray() );
    assertIsText( page, 8 );
  }

  @Test
  public void errorsWhenAddingAPipeline() throws Exception {
    // The parser's message names the tags.
    for ( BaseHttpServlet servlet : Arrays.asList( new AddTransServlet( transMap, null ), new AddJobServlet( jobMap, null ) ) ) {
      when( request.getReader() ).thenReturn( new BufferedReader( new StringReader( "<wrongtag></other>" ) ) );
      written.getBuffer().setLength( 0 );
      String page = page( servlet, servlet instanceof AddJobServlet ? AddJobServlet.CONTEXT_PATH : AddTransServlet.CONTEXT_PATH );
      assertTrue( page, page.contains( "&lt;/wrongtag&gt;" ) );
      assertFalse( page, page.contains( "</wrongtag>" ) );
    }
  }

  @Test
  public void errorsWhenPausing() throws Exception {
    when( transMap.getTransformation( any( CarteObjectEntry.class ) ) ).thenThrow( new IllegalStateException( NAME ) );
    assertIsText( page( new PauseTransServlet( transMap ), PauseTransServlet.CONTEXT_PATH ), 1 );
  }

  @Test
  public void theRunsIdInALink() throws Exception {
    parameter( "id", NAME );
    doThrow( new IllegalStateException( "init" ) ).when( trans ).prepareExecution( any( String[].class ) );
    assertIsText( page( new PrepareExecutionTransServlet( transMap ), PrepareExecutionTransServlet.CONTEXT_PATH ), 0 );
  }
}
