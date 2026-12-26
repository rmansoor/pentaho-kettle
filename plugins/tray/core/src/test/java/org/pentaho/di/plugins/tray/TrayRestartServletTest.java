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

/** CWDI-459: Tray asks the worker to restart, or whether it answers. */
public class TrayRestartServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayRestart/";
  private static final long NOW = 1_765_500_000L;

  private final TraySignature signatures = new TraySignature();
  private final List<String> asked = new ArrayList<>();
  private boolean restarting;
  private int status;
  private int nonce;

  private final TrayRestartServlet.Restarter restarter = new TrayRestartServlet.Restarter() {
    @Override public Integer restart( String requestedBy ) {
      if ( restarting ) {
        return null;
      }
      restarting = true;
      asked.add( requestedBy );
      return 2;
    }

    @Override public boolean isRestarting() {
      return restarting;
    }
  };

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  private JsonNode call( String body, String signature ) throws Exception {
    TrayRestartServlet servlet = new TrayRestartServlet( restarter, signatures, () -> SECRET, () -> NOW );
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

  private JsonNode signedCall( String body ) throws Exception {
    return call( body, sign( body ) );
  }

  @Test
  public void aPingSaysTheWorkerAnswersAndDoesNothing() throws Exception {
    JsonNode a = signedCall( "{\"action\":\"ping\"}" );
    assertEquals( 200, status );
    assertTrue( a.path( "ok" ).asBoolean() );
    assertFalse( a.path( "restarting" ).asBoolean() );
    assertTrue( asked.isEmpty() );
  }

  @Test
  public void aRestartIsTakenAtOnceAndSaysHowManyRunsItStops() throws Exception {
    JsonNode a = signedCall( "{\"action\":\"restart\",\"requestedBy\":\"admin\"}" );
    assertEquals( 202, status );
    assertEquals( 2, a.path( "stopping" ).asInt() );
    assertEquals( List.of( "admin" ), asked );
    assertTrue( signedCall( "{\"action\":\"ping\"}" ).path( "restarting" ).asBoolean() );
  }

  @Test
  public void onlyOneRestartAtATime() throws Exception {
    signedCall( "{\"action\":\"restart\",\"requestedBy\":\"admin\"}" );
    JsonNode a = signedCall( "{\"action\":\"restart\",\"requestedBy\":\"other\"}" );
    assertEquals( 409, status );
    assertEquals( "already_restarting", a.path( "error" ).asText() );
    assertEquals( List.of( "admin" ), asked );
  }

  @Test
  public void anUnsignedOrReplayedRestartIsRefused() throws Exception {
    String body = "{\"action\":\"restart\",\"requestedBy\":\"admin\"}";
    call( body, null );
    assertEquals( 401, status );
    String signature = sign( body );
    call( body, signature );
    assertEquals( 202, status );
    restarting = false;
    call( body, signature );
    assertEquals( "the same signed call, sent again", 401, status );
    assertEquals( 1, asked.size() );
  }

  @Test
  public void anythingElseIsABadRequest() throws Exception {
    signedCall( "{\"action\":\"reboot\"}" );
    assertEquals( 400, status );
    signedCall( "not json" );
    assertEquals( 400, status );
    assertTrue( asked.isEmpty() );
  }
}
