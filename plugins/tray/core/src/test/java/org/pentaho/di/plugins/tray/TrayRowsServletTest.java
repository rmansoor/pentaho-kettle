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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.core.logging.KettleLogStore;

/** trayRows (CWDI-332): who gets a step's rows, how many, and what stops them. */
public class TrayRowsServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayRows/";
  private static final long NOW = 1_765_500_000L;

  private final TraySignature signatures = new TraySignature();
  private final AtomicLong millis = new AtomicLong( 1_000_000 );
  private boolean https = true;
  private boolean allowHttp;
  private int nonce;
  private int status;
  private String answer;
  private boolean failWrites;
  private boolean serverRunsOnly;
  private int slots = Integer.MAX_VALUE;

  /** What the fake transformation does once started: writes these rows, then ends with this error. */
  private List<String> rows = List.of( "[1,\"a\"]", "[2,\"b\"]" );
  private String endError;
  private boolean endsByItself = true;
  private final AtomicReference<TrayRunRequest> seen = new AtomicReference<>();
  private final AtomicReference<String> seenStep = new AtomicReference<>();
  private final AtomicBoolean stopped = new AtomicBoolean();

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  @Before
  public void reset() {
    RunGate.reset();
    PreviewRows.clear();
  }

  private final TrayRowsServlet.Opener fake = ( request, step, feed ) -> {
    seen.set( request );
    seenStep.set( step );
    if ( !"out".equals( step ) ) {
      throw new TrayRunServlet.NotFoundException( "no step '" + step + "' in transformation t" );
    }
    return new TrayRowsServlet.Reading() {
      @Override
      public List<Map<String, Object>> fields() {
        return List.of( Map.of( "name", "id", "type", "Integer", "length", 9, "precision", 0 ),
          Map.of( "name", "label", "type", "String", "length", -1, "precision", -1 ) );
      }

      @Override
      public void start() {
        Thread t = new Thread( () -> {
          for ( String r : rows ) {
            if ( !feed.put( r ) ) {
              return;
            }
          }
          if ( endsByItself ) {
            feed.end( endError );
          }
        } );
        t.setDaemon( true );
        t.start();
      }

      @Override
      public void stop() {
        stopped.set( true );
      }
    };
  };

  private static String body( String more ) {
    return "{\"trayJobId\":\"0b6f4c1e-8f6a-4d55-9a54-0a3f1c2d3e4f\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"file\",\"path\":\"/etl/t.ktr\"},\"step\":\"out\","
      + "\"maxRows\":100,\"maxBytes\":100000,\"maxSeconds\":60" + ( more == null ? "" : "," + more ) + "}";
  }

  /** The answer's lines: JSON for an error, or the stream's lines. */
  private List<JsonNode> call( String body, String signature ) throws Exception {
    TrayRowsServlet servlet = new TrayRowsServlet( fake, () -> allowHttp, signatures, () -> SECRET, () -> NOW,
      millis::get, () -> serverRunsOnly, () -> slots );
    HttpServletRequest request = mock( HttpServletRequest.class );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( "POST" );
    when( request.isSecure() ).thenReturn( https );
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
      @Override public void write( int b ) throws IOException {
        if ( failWrites ) {
          throw new IOException( "the caller went away" );
        }
        stream.write( b );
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
    answer = writer + stream.toString( StandardCharsets.UTF_8 );
    List<JsonNode> lines = new ArrayList<>();
    for ( String line : answer.split( "\n" ) ) {
      if ( !line.isEmpty() ) {
        lines.add( JSON.readTree( line ) );
      }
    }
    return lines;
  }

  private String sign( String body ) {
    return TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, NOW, String.format( "nonce-%012d", ++nonce ),
      body.getBytes( StandardCharsets.UTF_8 ) );
  }

  private List<JsonNode> signedCall( String body ) throws Exception {
    return call( body, sign( body ) );
  }

  private static JsonNode last( List<JsonNode> lines ) {
    return lines.get( lines.size() - 1 );
  }

  @Test
  public void sendsTheFieldsThenTheRowsThenTheEnd() throws Exception {
    List<JsonNode> lines = signedCall( body( "\"parameters\":{\"REGION\":\"eu\"}" ) );
    assertEquals( 200, status );
    assertEquals( 4, lines.size() );
    assertEquals( "id", lines.get( 0 ).get( "fields" ).get( 0 ).get( "name" ).asText() );
    assertEquals( "[1,\"a\"]", lines.get( 1 ).toString() );
    assertEquals( "[2,\"b\"]", lines.get( 2 ).toString() );
    JsonNode end = last( lines );
    assertTrue( end.get( "end" ).asBoolean() );
    assertEquals( 2, end.get( "rows" ).asInt() );
    assertFalse( end.get( "truncated" ).asBoolean() );
    assertTrue( end.get( "stoppedBy" ).isNull() );
    assertTrue( end.get( "error" ).isNull() );
    // The run request is read by the same parser as trayRun.
    assertEquals( "/etl/t.ktr", seen.get().path );
    assertEquals( "eu", seen.get().parameters.get( "REGION" ) );
    assertEquals( "out", seenStep.get() );
    assertTrue( stopped.get() );
    assertEquals( 0, TrayRowsServlet.active() );
  }

  @Test
  public void exactlyMaxRowsIsNotTruncatedButOneMoreIs() throws Exception {
    JsonNode end = last( signedCall( body( null ).replace( "\"maxRows\":100", "\"maxRows\":2" ) ) );
    assertEquals( 2, end.get( "rows" ).asInt() );
    assertFalse( end.get( "truncated" ).asBoolean() );

    rows = List.of( "[1]", "[2]", "[3]" );
    end = last( signedCall( body( null ).replace( "\"maxRows\":100", "\"maxRows\":2" ) ) );
    assertEquals( 2, end.get( "rows" ).asInt() );
    assertTrue( end.get( "truncated" ).asBoolean() );
    assertEquals( "maxRows", end.get( "stoppedBy" ).asText() );
    assertTrue( stopped.get() );
  }

  @Test
  public void stopsAtMaxBytesWithoutHalfARow() throws Exception {
    rows = List.of( "[\"0123456789\"]", "[\"0123456789\"]", "[\"0123456789\"]" );
    List<JsonNode> lines = signedCall( body( null ).replace( "\"maxBytes\":100000", "\"maxBytes\":30" ) );
    JsonNode end = last( lines );
    assertEquals( 2, end.get( "rows" ).asInt() ); // each line is 15 bytes with its newline
    assertEquals( "maxBytes", end.get( "stoppedBy" ).asText() );
    assertEquals( 4, lines.size() );
  }

  @Test
  public void stopsAtMaxSeconds() throws Exception {
    endsByItself = false; // a transformation that never ends
    millis.set( 0 );
    Thread clock = new Thread( () -> {
      try {
        Thread.sleep( 300 );
      } catch ( InterruptedException e ) {
        return;
      }
      millis.set( 61_000 );
    } );
    clock.start();
    JsonNode end = last( signedCall( body( null ) ) );
    assertEquals( 2, end.get( "rows" ).asInt() );
    assertEquals( "maxSeconds", end.get( "stoppedBy" ).asText() );
    assertTrue( stopped.get() );
  }

  @Test
  public void aFailedTransformationSaysSoAtTheEnd() throws Exception {
    endError = "the transformation failed with 1 error(s); the worker's log says why";
    JsonNode end = last( signedCall( body( null ) ) );
    assertEquals( 200, status );
    assertEquals( endError, end.get( "error" ).asText() );
  }

  @Test
  public void whenTheCallerGoesAwayTheTransformationStops() throws Exception {
    failWrites = true;
    endsByItself = false;
    call( body( null ), sign( body( null ) ) );
    assertTrue( stopped.get() );
    assertEquals( 0, TrayRowsServlet.active() );
  }

  @Test
  public void unsignedCallsGetNoRows() throws Exception {
    call( body( null ), null );
    assertEquals( 401, status );
    assertNull( seen.get() );
    call( body( null ), sign( body( "\"step\":\"other\"" ) ) );
    assertEquals( 401, status );
    assertNull( seen.get() );
  }

  @Test
  public void noRowsOverPlainHttpUnlessAllowed() throws Exception {
    https = false;
    List<JsonNode> refused = signedCall( body( null ) );
    assertEquals( 403, status );
    assertEquals( "http_refused", refused.get( 0 ).get( "error" ).asText() );
    assertNull( seen.get() );
    allowHttp = true;
    signedCall( body( null ) );
    assertEquals( 200, status );
  }

  @Test
  public void badRequestsAreRefusedBeforeAnythingRuns() throws Exception {
    String[] bad = {
      body( null ).replace( "\"kind\":\"trans\"", "\"kind\":\"job\"" ),
      body( null ).replace( "\"step\":\"out\",", "" ),
      body( null ).replace( "\"maxRows\":100,", "" ),
      body( null ).replace( "\"maxSeconds\":60", "\"maxSeconds\":0" ),
      body( null ).replace( "\"maxSeconds\":60", "\"maxSeconds\":3601" ),
      body( null ).replace( "\"maxBytes\":100000", "\"maxBytes\":\"lots\"" ),
      body( null ).replace( "\"type\":\"file\"", "\"type\":\"ftp\"" ),
      "not json"
    };
    for ( String b : bad ) {
      List<JsonNode> a = signedCall( b );
      assertEquals( b, 400, status );
      assertEquals( "invalid_request", a.get( 0 ).get( "error" ).asText() );
    }
    assertNull( seen.get() );
  }

  @Test
  public void aMissingStepIs404() throws Exception {
    List<JsonNode> a = signedCall( body( null ).replace( "\"step\":\"out\"", "\"step\":\"nope\"" ) );
    assertEquals( 404, status );
    assertEquals( "not_found", a.get( 0 ).get( "error" ).asText() );
    assertEquals( 0, TrayRowsServlet.active() );
  }

  @Test
  public void noNewReadsWhileShuttingDown() throws Exception {
    RunGate.close();
    try {
      signedCall( body( null ) );
      assertEquals( 503, status );
      assertNull( seen.get() );
    } finally {
      RunGate.reset();
    }
  }

  // ---- CWDI-329: the rows a preview of the Pentaho Server kept, handed over once.

  private static final String JOB = "5d2e8a10-3c4b-4f6e-9a1b-2c3d4e5f6a7b";

  private static String kept( long maxSeconds ) {
    return "{\"trayJobId\":\"" + JOB + "\",\"kept\":true,\"maxBytes\":100000,\"maxSeconds\":" + maxSeconds + "}";
  }

  private static PreviewRows.Kept keptRows( int cap, String... rows ) {
    PreviewRows.Kept k = new PreviewRows.Kept( List.of( Map.of( "name", "id", "type", "Integer", "length", 9,
      "precision", 0 ) ), cap );
    for ( String r : rows ) {
      k.add( r );
    }
    PreviewRows.collect( JOB, k );
    return k;
  }

  @Test
  public void keptRowsAreHandedOverOnceAndNothingIsOpened() throws Exception {
    PreviewRows.Kept k = keptRows( 2, "[1]", "[2]", "[3]" );
    PreviewRows.ended( JOB, k, null );
    List<JsonNode> lines = signedCall( kept( 60 ) );
    assertEquals( 200, status );
    assertEquals( 4, lines.size() );
    assertEquals( "id", lines.get( 0 ).get( "fields" ).get( 0 ).get( "name" ).asText() );
    assertEquals( "[1]", lines.get( 1 ).toString() );
    JsonNode end = last( lines );
    assertEquals( 2, end.get( "rows" ).asInt() );
    assertEquals( "the preview's row count", "maxRows", end.get( "stoppedBy" ).asText() );
    assertTrue( end.get( "truncated" ).asBoolean() );
    assertNull( "a kept read loads and runs nothing", seen.get() );

    signedCall( kept( 60 ) );
    assertEquals( "read once", 404, status );
    assertTrue( answer, answer.contains( TrayRowsServlet.NO_ROWS ) );
  }

  @Test
  public void everyJobWithoutRowsGetsTheSameAnswer() throws Exception {
    signedCall( kept( 60 ) );
    assertEquals( 404, status );
    String none = answer;
    keptRows( 5, "[1]" );
    signedCall( kept( 60 ).replace( JOB, "00000000-0000-4000-8000-000000000000" ) );
    assertEquals( 404, status );
    assertEquals( none, answer );
  }

  @Test
  public void onlyASignedCallGetsThem() throws Exception {
    PreviewRows.Kept k = keptRows( 5, "[1]" );
    PreviewRows.ended( JOB, k, null );
    call( kept( 60 ), null );
    assertTrue( String.valueOf( status ), status == 401 || status == 403 );
    call( kept( 60 ), sign( kept( 59 ) ) );
    assertTrue( String.valueOf( status ), status == 401 || status == 403 );
    assertSame( "still kept for Tray", k, PreviewRows.find( JOB ) );
    https = false;
    signedCall( kept( 60 ) );
    assertEquals( "over plain http only with log_allow_http", 403, status );
    assertSame( k, PreviewRows.find( JOB ) );
  }

  @Test
  public void aRunStillGoingIsWaitedForUntilMaxSeconds() throws Exception {
    keptRows( 5, "[1]" );
    List<JsonNode> lines = signedCall( kept( 1 ) );
    assertEquals( 200, status );
    assertEquals( "maxSeconds", last( lines ).get( "stoppedBy" ).asText() );
    assertEquals( 1, last( lines ).get( "rows" ).asInt() );
    assertNull( "freed", PreviewRows.find( JOB ) );
  }

  @Test
  public void theRunsErrorIsPassedOnAndACallerThatGoesAwayStillFreesThem() throws Exception {
    PreviewRows.Kept k = keptRows( 5, "[1]" );
    PreviewRows.ended( JOB, k, "the transformation failed with 1 error(s); the worker's log says why" );
    assertTrue( last( signedCall( kept( 60 ) ) ).get( "error" ).asText().contains( "failed" ) );

    PreviewRows.ended( JOB, keptRows( 5, "[1]" ), null );
    failWrites = true;
    call( kept( 60 ), sign( kept( 60 ) ) );
    assertNull( PreviewRows.find( JOB ) );
  }

  @Test
  public void aWorkerForServerRunsReadsNoFileOrRepositoryPipeline() throws Exception {
    serverRunsOnly = true;
    JsonNode answer = signedCall( body( null ) ).get( 0 );
    assertEquals( 409, status );
    assertEquals( "server_runs_only", answer.path( "error" ).asText() );
    assertNull( seen.get() ); // nothing was loaded
  }

  @Test
  public void aWorkerNotSetUpForServerRunsReadsNoneOfTheirs() throws Exception {
    String server = "{\"trayJobId\":\"0b6f4c1e-8f6a-4d55-9a54-0a3f1c2d3e4f\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"server\"},\"runId\":\"8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f\",\"attempt\":1,"
      + "\"serverUrl\":\"https://s/pentaho\",\"step\":\"out\",\"maxRows\":100,\"maxBytes\":100000,\"maxSeconds\":60,"
      + "\"format\":\"arrow\",\"scan\":{\"service\":\"sales.orders\",\"version\":\"1.4\","
      + "\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"}],\"pushDown\":null}}";
    JsonNode answer = signedCall( server ).get( 0 );
    assertEquals( answer.toString(), 409, status );
    assertEquals( "server_runs_off", answer.path( "error" ).asText() );
    assertNull( seen.get() );
  }

  @Test
  public void readsNeverPassTheWorkersSlots() throws Exception {
    slots = 1;
    java.lang.reflect.Field f = TrayRowsServlet.class.getDeclaredField( "ACTIVE" );
    f.setAccessible( true );
    java.util.concurrent.atomic.AtomicInteger active = (java.util.concurrent.atomic.AtomicInteger) f.get( null );
    active.incrementAndGet(); // one read going on
    try {
      JsonNode answer = signedCall( body( null ) ).get( 0 );
      assertEquals( 503, status );
      assertEquals( "busy", answer.path( "error" ).asText() );
      assertTrue( answer.path( "retryAfterSeconds" ).asInt() > 0 );
      assertNull( seen.get() );
    } finally {
      active.decrementAndGet();
    }
    signedCall( body( null ) ); // the slot is free again
    assertEquals( 200, status );
    assertEquals( 0, TrayRowsServlet.active() );
  }
}
