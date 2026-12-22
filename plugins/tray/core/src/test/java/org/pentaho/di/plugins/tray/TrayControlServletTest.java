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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;

/** trayControl (CWDI-247): who may stop a run, and that the answer says what is really known. */
public class TrayControlServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayControl/";
  private static final long NOW = 1_765_500_000L;

  private final TraySignature signatures = new TraySignature();
  private final List<String> did = new ArrayList<>();
  private String state = "running";
  private int status;
  private int nonce;

  private final TrayControlServlet.Run run = new TrayControlServlet.Run() {
    @Override public String state() {
      return state;
    }

    @Override public void stop() {
      did.add( "stop" );
      state = "stopping";
    }

    @Override public void pause() {
      did.add( "pause" );
      state = "paused";
    }

    @Override public void resume() {
      did.add( "resume" );
      state = "running";
    }
  };

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  private JsonNode call( String body, String signature ) throws Exception {
    TrayControlServlet servlet = new TrayControlServlet( ( kind, id ) -> "carte-1".equals( id ) ? run : null, signatures,
      () -> SECRET, () -> NOW );
    HttpServletRequest request = mock( HttpServletRequest.class );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( "POST" );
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
    StringWriter out = new StringWriter();
    when( response.getWriter() ).thenReturn( new PrintWriter( out ) );
    servlet.doGet( request, response );
    ArgumentCaptor<Integer> code = ArgumentCaptor.forClass( Integer.class );
    verify( response ).setStatus( code.capture() );
    status = code.getValue();
    return JSON.readTree( out.toString() );
  }

  private String sign( String body ) {
    return TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, NOW, String.format( "nonce-%012d", ++nonce ),
      body.getBytes( StandardCharsets.UTF_8 ) );
  }

  private static String ask( String kind, String action ) {
    return "{\"kind\":\"" + kind + "\",\"carteId\":\"carte-1\",\"action\":\"" + action + "\"}";
  }

  private JsonNode signedCall( String body ) throws Exception {
    return call( body, sign( body ) );
  }

  private void assertAnswer( boolean applied, String expected, JsonNode answer ) {
    assertEquals( 200, status );
    assertEquals( applied, answer.get( "applied" ).asBoolean() );
    assertEquals( expected, answer.get( "state" ).asText() );
  }

  @Test
  public void pausesResumesAndStopsARun() throws Exception {
    assertAnswer( true, "paused", signedCall( ask( "trans", "pause" ) ) );
    assertAnswer( true, "running", signedCall( ask( "trans", "resume" ) ) );
    assertAnswer( true, "stopping", signedCall( ask( "job", "stop" ) ) );
    assertEquals( List.of( "pause", "resume", "stop" ), did );
  }

  @Test
  public void saysWhatIsSoWhenThereIsNothingToDo() throws Exception {
    for ( String ended : List.of( "finished", "failed", "stopped", "stopping", "waiting" ) ) {
      state = ended;
      for ( String action : List.of( "stop", "pause", "resume" ) ) {
        assertAnswer( false, ended, signedCall( ask( "trans", action ) ) );
      }
    }
    state = "running";
    assertAnswer( false, "running", signedCall( ask( "trans", "resume" ) ) );
    state = "paused";
    assertAnswer( false, "paused", signedCall( ask( "trans", "pause" ) ) );
    assertTrue( did.isEmpty() );
  }

  @Test
  public void onlyTrayMayAsk() throws Exception {
    String body = ask( "trans", "stop" );
    call( body, null );
    assertEquals( 401, status );
    call( body, sign( ask( "trans", "pause" ) ) );
    assertEquals( 401, status );
    assertTrue( did.isEmpty() );
    String once = sign( body );
    call( body, once );
    assertEquals( 200, status );
    state = "running";
    call( body, once );
    assertEquals( 401, status );
    assertEquals( List.of( "stop" ), did );
  }

  @Test
  public void badRequestsAndUnknownRunsChangeNothing() throws Exception {
    for ( String bad : List.of( "not json", "{}", ask( "script", "stop" ), ask( "trans", "kill" ), ask( "job", "pause" ),
      ask( "job", "resume" ), "{\"kind\":\"job\",\"carteId\":\"carte-1\"}" ) ) {
      signedCall( bad );
      assertEquals( bad, 400, status );
    }
    assertEquals( "not_found", signedCall( ask( "job", "stop" ).replace( "carte-1", "nope" ) ).get( "error" ).asText() );
    assertEquals( 404, status );
    assertTrue( did.isEmpty() );
  }

  @Test
  public void aRunIsStoppingUntilItHasReallyEnded() {
    Trans trans = mock( Trans.class );
    assertEquals( "waiting", TrayControlServlet.state( trans ) );
    when( trans.isRunning() ).thenReturn( true );
    assertEquals( "running", TrayControlServlet.state( trans ) );
    when( trans.isPaused() ).thenReturn( true );
    assertEquals( "paused", TrayControlServlet.state( trans ) );
    when( trans.isStopped() ).thenReturn( true );
    assertEquals( "stopping", TrayControlServlet.state( trans ) );
    when( trans.isFinished() ).thenReturn( true );
    assertEquals( "stopped", TrayControlServlet.state( trans ) );

    Job job = mock( Job.class );
    assertEquals( "waiting", TrayControlServlet.state( job ) );
    when( job.isActive() ).thenReturn( true );
    assertEquals( "running", TrayControlServlet.state( job ) );
    when( job.isStopped() ).thenReturn( true );
    assertEquals( "stopping", TrayControlServlet.state( job ) );
    when( job.isFinished() ).thenReturn( true );
    assertEquals( "stopped", TrayControlServlet.state( job ) );
    assertFalse( did.contains( "stop" ) );
  }
}
