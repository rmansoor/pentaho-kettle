/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;
import org.pentaho.di.trans.Trans;

/**
 * CWDI-509: a read of rows whose transformation fails must end with an error that names the failed step and its
 * first error line, never as a normal end. Kettle marks a transformation stopped when a step fails, which used to
 * hide the failure from NDJSON reads (CWDI-332) and previews (CWDI-329).
 */
public class FailedReadTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayRows/";
  private static final long NOW = 1_765_500_000L;
  private static final String DB = "mem:hds509;DB_CLOSE_DELAY=-1;LAZY_QUERY_EXECUTION=TRUE";
  private static File dir;
  private static File ktr;
  private static Connection keepAlive;

  private final TraySignature signatures = new TraySignature();
  private int nonce;
  private int status;
  private byte[] answer;

  @BeforeClass
  public static void pipeline() throws Exception {
    KettleEnvironment.init( false );
    keepAlive = DriverManager.getConnection( "jdbc:h2:" + DB, "sa", "" );
    try ( Statement s = keepAlive.createStatement() ) {
      s.execute( "CREATE TABLE orders (\"id\" BIGINT)" );
      s.execute( "INSERT INTO orders SELECT X FROM SYSTEM_RANGE(1, 1000)" );
    }
    dir = Files.createTempDirectory( "hds-509" ).toFile();
    TransMeta meta = new TransMeta();
    meta.setName( "failing" );
    DatabaseMeta db = new DatabaseMeta( "hds", "H2", "Native", "", DB, "-1", "sa", "" );
    meta.addDatabase( db );
    TableInputMeta in = new TableInputMeta();
    in.setDefault();
    in.setDatabaseMeta( db );
    // A lazy query fails in the database at row 900, while the step is fetching rows: the step logs the error, and Kettle stops the transformation.
    in.setSQL( "SELECT \"id\" FROM orders WHERE 1 / (\"id\" - 900) IS NOT NULL" );
    StepMeta orders = new StepMeta( "orders", in );
    StepMeta service = new StepMeta( "service", new DummyTransMeta() );
    for ( StepMeta s : List.of( orders, service ) ) {
      s.setDraw( true );
      meta.addStep( s );
    }
    meta.addTransHop( new TransHopMeta( orders, service ) );
    ktr = new File( dir, "failing.ktr" );
    Files.writeString( ktr.toPath(), meta.getXML(), StandardCharsets.UTF_8 );
  }

  @AfterClass
  public static void cleanUp() throws Exception {
    if ( keepAlive != null ) {
      keepAlive.close();
    }
    if ( dir != null ) {
      for ( File f : dir.listFiles() ) {
        f.delete();
      }
      dir.delete();
    }
  }

  @Before
  public void reset() {
    RunGate.reset();
  }

  private static String body( String more ) {
    return "{\"trayJobId\":\"0b6f4c1e-8f6a-4d55-9a54-0a3f1c2d3e50\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"file\",\"path\":" + JSON.valueToTree( ktr.getAbsolutePath() ) + "},\"step\":\"service\","
      + "\"maxRows\":100000,\"maxBytes\":100000000,\"maxSeconds\":60" + more + "}";
  }

  @Test
  public void anNdjsonReadOfAFailedTransformationEndsWithTheStepAndItsReason() throws Exception {
    call( body( "" ) );
    assertEquals( 200, status );
    String[] lines = new String( answer, StandardCharsets.UTF_8 ).strip().split( "\n" );
    JsonNode end = JSON.readTree( lines[ lines.length - 1 ] );
    assertTrue( end.get( "end" ).asBoolean() );
    String error = end.get( "error" ).asText( null );
    assertTrue( "the end says the transformation failed: " + end, error != null
      && error.startsWith( "the transformation failed: the step \"orders\" failed: " ) );
    // The step's first error line (RunErrors, as for a failed run): Table input's own words for the failed fetch.
    assertTrue( "the reason is the step's first error line: " + error, error.endsWith( "Couldn't get row from result set" ) );
    assertEquals( lines.length - 2, end.get( "rows" ).asLong() );
    assertFalse( "the rows were cut short: " + end, end.get( "truncated" ).asBoolean() ); // not a limit: an error
  }

  @Test
  public void aScanOfAFailedPipelineEndsWithTheSameReason() throws Exception {
    call( body( ",\"format\":\"arrow\",\"scan\":{\"service\":\"sales.failing\",\"version\":\"none\","
      + "\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"pushDown\":null}" ) );
    assertEquals( 200, status );
    ByteArrayInputStream all = new ByteArrayInputStream( answer );
    try ( BufferAllocator a = new RootAllocator(); ArrowStreamReader r = new ArrowStreamReader( all, a ) ) {
      while ( r.loadNextBatch() ) {
        // the rows before the failure, if any
      }
      JsonNode end = JSON.readTree( new String( all.readAllBytes(), StandardCharsets.UTF_8 ).strip() );
      String error = end.get( "error" ).asText( null );
      assertTrue( "the end says the pipeline failed: " + end, error != null
        && error.startsWith( "the transformation failed: the step \"orders\" failed: " ) );
    }
  }

  @Test
  public void onlyErrorsOrAStopByOthersEndARead() {
    Trans ok = mock( Trans.class );
    assertNull( KettleRowOpener.endError( ok ) );

    Trans stopped = mock( Trans.class );
    when( stopped.isStopped() ).thenReturn( true );
    assertEquals( "the transformation was stopped on the worker before its end", KettleRowOpener.endError( stopped ) );

    Trans failed = mock( Trans.class ); // Kettle's way: a failed step stops the transformation too
    when( failed.getErrors() ).thenReturn( 2 );
    when( failed.isStopped() ).thenReturn( true );
    assertEquals( "the transformation failed: 2 errors", KettleRowOpener.endError( failed ) );
  }

  private void call( String body ) throws Exception {
    String signature = TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, NOW,
      String.format( "nonce-%012d", ++nonce ), body.getBytes( StandardCharsets.UTF_8 ) );
    TrayRowsServlet servlet = new TrayRowsServlet( new KettleRowOpener( null ), () -> true, signatures, () -> SECRET,
      () -> NOW, System::currentTimeMillis );
    HttpServletRequest request = mock( HttpServletRequest.class );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( "POST" );
    when( request.isSecure() ).thenReturn( true );
    when( request.getRequestURI() ).thenReturn( PATH );
    when( request.getHeader( TraySignature.HEADER ) ).thenReturn( signature );
    when( request.getContentLength() ).thenReturn( bytes.length );
    when( request.getInputStream() ).thenReturn( new ServletInputStream() {
      @Override public int read() {
        return in.read();
      }
      @Override public boolean isFinished() {
        return in.available() == 0;
      }
      @Override public boolean isReady() {
        return true;
      }
      @Override public void setReadListener( jakarta.servlet.ReadListener listener ) {
      }
    } );
    StringWriter writer = new StringWriter();
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    when( response.getWriter() ).thenReturn( new PrintWriter( writer ) );
    when( response.getOutputStream() ).thenReturn( new ServletOutputStream() {
      @Override public void write( int b ) {
        stream.write( b );
      }
      @Override public void write( byte[] b, int off, int len ) {
        stream.write( b, off, len );
      }
      @Override public boolean isReady() {
        return true;
      }
      @Override public void setWriteListener( WriteListener listener ) {
      }
    } );
    servlet.doGet( request, response );
    ArgumentCaptor<Integer> code = ArgumentCaptor.forClass( Integer.class );
    org.mockito.Mockito.verify( response, org.mockito.Mockito.atLeastOnce() ).setStatus( code.capture() );
    status = code.getValue();
    answer = stream.toByteArray();
  }
}
