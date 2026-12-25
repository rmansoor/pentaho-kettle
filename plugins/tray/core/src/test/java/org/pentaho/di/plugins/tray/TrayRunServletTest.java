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
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.exception.KettleException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public class TrayRunServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ID = "6f1c2d7e-0001-4a1b-8c2d-000000000001";

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  private int status;
  private final StringWriter out = new StringWriter();

  static final String SECRET = "worker-secret-0123456789";
  static final long NOW = 1_765_500_000L;
  private final TraySignature signatures = new TraySignature();
  private int nonce;

  private TrayRunServlet servlet( TrayRunServlet.RunStarter starter ) {
    return new TrayRunServlet( starter, signatures, () -> SECRET, () -> NOW );
  }

  /** A signature as Tray makes it, for this body, now, with a fresh nonce. */
  private String signed( String method, String body ) {
    return TraySignature.sign( TraySignature.key( SECRET ), method, "/kettle/trayRun/", NOW,
      String.format( "nonce-%012d", ++nonce ), body.getBytes( StandardCharsets.UTF_8 ) );
  }

  private JsonNode call( TrayRunServlet servlet, String method, String body ) throws Exception {
    return call( servlet, method, body, signed( method, body ) );
  }

  private JsonNode call( TrayRunServlet servlet, String method, String body, String signature ) throws Exception {
    HttpServletRequest request = mock( HttpServletRequest.class );
    when( request.getRequestURI() ).thenReturn( "/kettle/trayRun/" );
    out.getBuffer().setLength( 0 );
    when( request.getHeader( TraySignature.HEADER ) ).thenReturn( signature );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( method );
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
    when( response.getWriter() ).thenReturn( new PrintWriter( out ) );
    servlet.doGet( request, response );
    org.mockito.ArgumentCaptor<Integer> code = org.mockito.ArgumentCaptor.forClass( Integer.class );
    verify( response ).setStatus( code.capture() );
    status = code.getValue();
    return JSON.readTree( out.toString() );
  }

  private static String body( String kind, String type, String path, String extra ) {
    return "{\"trayJobId\":\"" + ID + "\",\"kind\":\"" + kind + "\",\"source\":{\"type\":\"" + type + "\",\"path\":\""
      + path + "\"}" + ( extra == null ? "" : "," + extra ) + "}";
  }

  @Test
  public void aWorkerForServerRunsRefusesFilesAndRepositories() throws Exception {
    java.util.List<String> started = new java.util.ArrayList<>();
    TrayRunServlet servlet = new TrayRunServlet( request -> {
      started.add( "x" );
      return null;
    }, signatures, () -> SECRET, () -> NOW, () -> true );
    for ( String type : new String[] { "file", "repository" } ) {
      JsonNode answer = call( servlet, "POST", body( "trans", type, "/a.ktr", null ) );
      assertEquals( 409, status );
      assertEquals( "server_runs_only", answer.get( "error" ).asText() );
    }
    assertTrue( started.isEmpty() );
    // Still only Tray gets an answer about it.
    call( servlet, "POST", body( "trans", "file", "/a.ktr", null ), "t=1,n=x,v1=00" );
    assertEquals( 401, status );
  }

  private static final String SERVER_RUN = "{\"trayJobId\":\"" + ID + "\",\"kind\":\"trans\",\"source\":{\"type\":\"server\"},"
    + "\"runId\":\"8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f\",\"attempt\":3,\"serverUrl\":\"https://s/pentaho\"%s}";

  @Test
  public void aServerRunIsToldApartFromOtherFailures() throws Exception {
    String body = String.format( SERVER_RUN, "" );
    JsonNode answer = call( servlet( request -> {
      throw new AssertionError( "not set up for it" );
    } ), "POST", body );
    assertEquals( 409, status );
    assertEquals( "server_runs_off", answer.get( "error" ).asText() );

    answer = call( new TrayRunServlet( request -> {
      throw new ServerRunClaim.Unreachable( "down" );
    }, signatures, () -> SECRET, () -> NOW, () -> true ), "POST", body );
    assertEquals( 503, status );
    assertEquals( "server_unreachable", answer.get( "error" ).asText() );
    assertFalse( answer.has( "busy" ) );

    // CWDI-435: busy keeps the code an older Tray knows, and says busy and when to ask again
    answer = call( new TrayRunServlet( request -> {
      throw new ServerRunClaim.Busy( 40 );
    }, signatures, () -> SECRET, () -> NOW, () -> true ), "POST", body );
    assertEquals( 503, status );
    assertEquals( "server_unreachable", answer.get( "error" ).asText() );
    assertTrue( answer.get( "busy" ).asBoolean() );
    assertEquals( 40, answer.get( "retryAfterSeconds" ).asInt() );

    answer = call( new TrayRunServlet( request -> {
      throw new ServerRunPackage.Refused( "no" );
    }, signatures, () -> SECRET, () -> NOW, () -> true ), "POST", body );
    assertEquals( 409, status );
    assertEquals( "package_refused", answer.get( "error" ).asText() );

    answer = call( new TrayRunServlet( request -> {
      assertEquals( 3, request.attempt );
      return new TrayRunServlet.Started( "c1", "load" );
    }, signatures, () -> SECRET, () -> NOW, () -> true ), "POST", body );
    assertEquals( 200, status );
    assertEquals( "c1", answer.get( "carteId" ).asText() );
  }

  @Test
  public void valuesInAServerRunsRequestAreRefused() throws Exception {
    TrayRunServlet servlet = new TrayRunServlet( request -> {
      throw new AssertionError( "started" );
    }, signatures, () -> SECRET, () -> NOW, () -> true );
    for ( String extra : new String[] { ",\"parameters\":{\"A\":\"b\"}", ",\"variables\":{}", ",\"logLevel\":\"Basic\"" } ) {
      JsonNode answer = call( servlet, "POST", String.format( SERVER_RUN, extra ) );
      assertEquals( 400, status );
      assertEquals( "invalid_request", answer.get( "error" ).asText() );
    }
  }

  @Test
  public void aCarteThatIsStoppingStartsNothingAndSaysSo() throws Exception {
    RunGate.close();
    try {
      AtomicReference<TrayRunRequest> seen = new AtomicReference<>();
      JsonNode answer = call( servlet( r -> {
        seen.set( r );
        return new TrayRunServlet.Started( "carte-123", "load_dw" );
      } ), "POST", body( "trans", "file", "/etl/load_dw.ktr", null ) );
      assertEquals( 503, status );
      assertEquals( "shutting_down", answer.get( "error" ).asText() );
      org.junit.Assert.assertNull( seen.get() );
      call( servlet( r -> null ), "POST", "{}", "v1 t=1,n=unsigned-unsigned-unsigned,s=x" );
      assertEquals( "an unsigned caller learns nothing", 401, status );
    } finally {
      RunGate.reset();
    }
  }

  /** CWDI-445: while the worker's memory is high, it starts nothing new and says when to ask again. */
  @Test
  public void aWorkerWhoseMemoryIsHighStartsNothingAndSaysWhenToAskAgain() throws Exception {
    MemoryGuard.admission = r -> new MemoryGuard.Refusal(
      "this worker's memory is 91% full after garbage collection (its guard is at 85%)", MemoryGuard.RETRY_AFTER_SECONDS );
    try {
      AtomicReference<TrayRunRequest> seen = new AtomicReference<>();
      JsonNode answer = call( servlet( r -> {
        seen.set( r );
        return new TrayRunServlet.Started( "carte-123", "load_dw" );
      } ), "POST", body( "trans", "file", "/etl/load_dw.ktr", null ) );
      assertEquals( 503, status );
      assertEquals( "memory_high", answer.get( "error" ).asText() );
      assertEquals( "this worker's memory is 91% full after garbage collection (its guard is at 85%)",
        answer.get( "message" ).asText() );
      assertEquals( MemoryGuard.RETRY_AFTER_SECONDS, answer.get( "retryAfterSeconds" ).asInt() );
      org.junit.Assert.assertNull( seen.get() );
    } finally {
      MemoryGuard.admission = MemoryGuard::admission;
    }
  }

  @Test
  public void aValidRequestStartsTheRunAndAnswersItsCarteId() throws Exception {
    AtomicReference<TrayRunRequest> seen = new AtomicReference<>();
    TrayRunServlet servlet = servlet( r -> {
      seen.set( r );
      return new TrayRunServlet.Started( "carte-123", "load_dw" );
    } );
    JsonNode answer = call( servlet, "POST", body( "trans", "file", "/etl/load_dw.ktr",
      "\"parameters\":{\"DB_PASSWORD\":\"s3cret\"},\"variables\":{\"REGION\":\"eu\"},\"logLevel\":\"Detailed\"" ) );
    assertEquals( 200, status );
    assertEquals( "carte-123", answer.get( "carteId" ).asText() );
    assertEquals( "load_dw", answer.get( "name" ).asText() );
    TrayRunRequest r = seen.get();
    assertEquals( TrayRunRequest.Kind.TRANS, r.kind );
    assertFalse( r.repository );
    assertEquals( "/etl/load_dw.ktr", r.path );
    assertEquals( "s3cret", r.parameters.get( "DB_PASSWORD" ) );
    assertEquals( "eu", r.variables.get( "REGION" ) );
    assertEquals( "Detailed", r.logLevel );
    assertEquals( ID, r.trayJobId );
    assertFalse( "values never echo back", out.toString().contains( "s3cret" ) );
  }

  @Test
  public void aRepositoryJobIsPassedThrough() throws Exception {
    AtomicReference<TrayRunRequest> seen = new AtomicReference<>();
    TrayRunServlet servlet = servlet( r -> {
      seen.set( r );
      return new TrayRunServlet.Started( "c", "nightly" );
    } );
    call( servlet, "POST", "{\"trayJobId\":\"" + ID.toUpperCase() + "\",\"kind\":\"job\",\"source\":{\"type\":"
      + "\"repository\",\"path\":\"/public/nightly\",\"repository\":\"prod\"}}" );
    assertEquals( 200, status );
    assertTrue( seen.get().repository );
    assertEquals( TrayRunRequest.Kind.JOB, seen.get().kind );
    assertEquals( "prod", seen.get().repositoryName );
    assertEquals( "the id is normalised", ID, seen.get().trayJobId );
    assertNull( seen.get().logLevel );
  }

  @Test
  public void badRequestsAre400AndNeverStartAnything() throws Exception {
    TrayRunServlet servlet = servlet( r -> {
      throw new AssertionError( "must not start" );
    } );
    String[] bad = {
      "{not json",
      "[]",
      "{\"kind\":\"job\",\"source\":{\"type\":\"file\",\"path\":\"/a.kjb\"}}",
      body( "job", "file", "/a.kjb", null ).replace( ID, "not-a-uuid" ),
      body( "other", "file", "/a.kjb", null ),
      body( "job", "ftp", "/a.kjb", null ),
      body( "job", "file", "", null ),
      body( "job", "file", "/a.kjb", "\"parameters\":{\"bad name\":\"x\"}" ),
      body( "job", "file", "/a.kjb", "\"parameters\":{\"X\":1}" ),
      body( "job", "file", "/a.kjb", "\"variables\":[]" ),
      body( "job", "file", "/a.kjb", "\"variables\":{\"X\":\"" + new String( new char[ 4097 ] ).replace( '\0', 'v' )
        + "\"}" ),
    };
    for ( String b : bad ) {
      out.getBuffer().setLength( 0 );
      JsonNode answer = call( servlet, "POST", b );
      assertEquals( b, 400, status );
      assertEquals( "invalid_request", answer.get( "error" ).asText() );
    }
  }

  @Test
  public void onlyPostIsAccepted() throws Exception {
    JsonNode answer = call( servlet( r -> null ), "GET", "" );
    assertEquals( 405, status );
    assertEquals( "method_not_allowed", answer.get( "error" ).asText() );
  }

  @Test
  public void aMissingSourceIs404AndAKettleFailureIs500() throws Exception {
    JsonNode missing = call( servlet( r -> {
      throw new TrayRunServlet.NotFoundException( "no file /a.kjb on this worker" );
    } ), "POST", body( "job", "file", "/a.kjb", null ) );
    assertEquals( 404, status );
    assertEquals( "not_found", missing.get( "error" ).asText() );
    assertEquals( "no file /a.kjb on this worker", missing.get( "message" ).asText() );

    out.getBuffer().setLength( 0 );
    JsonNode failed = call( servlet( r -> {
      throw new KettleException( "Unable to load the transformation" );
    } ), "POST", body( "trans", "file", "/a.ktr", null ) );
    assertEquals( 500, status );
    assertEquals( "start_failed", failed.get( "error" ).asText() );
    assertTrue( failed.get( "message" ).asText().contains( "Unable to load the transformation" ) );
  }

  @Test
  public void whatCantStartAnywhereIs422WithItsReason() throws Exception {
    JsonNode answer = call( servlet( r -> {
      throw new RunCannotStart( RunCannotStart.MISSING_PLUGIN, "this worker has no plugin for the step 'a' (X)" );
    } ), "POST", body( "trans", "file", "/a.ktr", null ) );
    assertEquals( 422, status );
    assertEquals( "cannot_start", answer.get( "error" ).asText() );
    assertEquals( "start_missing_plugin", answer.get( "reason" ).asText() );
    assertEquals( "this worker has no plugin for the step 'a' (X)", answer.get( "message" ).asText() );
  }

  // ---- CWDI-217: only Tray's signature gets a run started.

  @Test
  public void anUnsignedOrWronglySignedCallStartsNothing() throws Exception {
    java.util.concurrent.atomic.AtomicInteger started = new java.util.concurrent.atomic.AtomicInteger();
    TrayRunServlet servlet = servlet( r -> {
      started.incrementAndGet();
      return new TrayRunServlet.Started( "c", "n" );
    } );
    String body = body( "job", "file", "/etl/a.kjb", null );

    JsonNode none = call( servlet, "POST", body, null );
    assertEquals( 401, status );
    assertEquals( "unauthorized", none.get( "error" ).asText() );

    String otherWorker = TraySignature.sign( TraySignature.key( "another-workers-secret-000" ), "POST", "/kettle/trayRun/",
      NOW, "nonce-other-000001", body.getBytes( StandardCharsets.UTF_8 ) );
    assertEquals( "the signature doesn't match", call( servlet, "POST", body, otherWorker ).get( "message" ).asText() );

    String forAnotherBody = signed( "POST", body( "job", "file", "/etl/other.kjb", null ) );
    assertEquals( "the signature doesn't match", call( servlet, "POST", body, forAnotherBody ).get( "message" ).asText() );

    String old = TraySignature.sign( TraySignature.key( SECRET ), "POST", "/kettle/trayRun/", NOW - 61,
      "nonce-old-0000001", body.getBytes( StandardCharsets.UTF_8 ) );
    assertTrue( call( servlet, "POST", body, old ).get( "message" ).asText().contains( "outside the 60 s window" ) );

    assertEquals( 0, started.get() );
  }

  @Test
  public void aSignedRequestCanBeUsedOnlyOnce() throws Exception {
    TrayRunServlet servlet = servlet( r -> new TrayRunServlet.Started( "c", "n" ) );
    String body = body( "job", "file", "/etl/a.kjb", null );
    String signature = signed( "POST", body );
    call( servlet, "POST", body, signature );
    assertEquals( 200, status );
    assertEquals( "this signed request was already used", call( servlet, "POST", body, signature ).get( "message" ).asText() );
    assertEquals( 401, status );
  }

  @Test
  public void withoutASecretYetTheWorkerRefusesEveryCall() throws Exception {
    TrayRunServlet servlet = new TrayRunServlet( r -> new TrayRunServlet.Started( "c", "n" ), signatures, () -> null, () -> NOW );
    String body = body( "job", "file", "/etl/a.kjb", null );
    assertTrue( call( servlet, "POST", body ).get( "message" ).asText().contains( "no Tray secret yet" ) );
    assertEquals( 401, status );
  }
}
