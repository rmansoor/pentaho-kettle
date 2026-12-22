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
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

/** trayDetails (CWDI-247): who gets a run's details, and over what. */
public class TrayDetailsServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayDetails/";
  private static final String GOOD = "{\"kind\":\"job\",\"carteId\":\"carte-1\"}";
  private static final long NOW = 1_765_500_000L;

  private final TraySignature signatures = new TraySignature();
  private boolean https = true;
  private boolean allowHttp;
  private List<SubRuns.Part> asked;
  private String answer;
  private int status;
  private int nonce;

  private Map<String, Object> read( String kind, String id, List<SubRuns.Part> path ) {
    asked = path;
    if ( !"carte-1".equals( id ) ) {
      return null;
    }
    return path.size() > 1 ? Map.of() : Map.of( "kind", kind, "layout", Map.of( "nodes", List.of( "a step" ) ) );
  }

  private JsonNode call( String body, String signature ) throws Exception {
    TrayDetailsServlet servlet =
      new TrayDetailsServlet( this::read, () -> allowHttp, signatures, () -> SECRET, () -> NOW );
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
    StringWriter out = new StringWriter();
    when( response.getWriter() ).thenReturn( new PrintWriter( out ) );
    servlet.doGet( request, response );
    ArgumentCaptor<Integer> code = ArgumentCaptor.forClass( Integer.class );
    verify( response ).setStatus( code.capture() );
    verify( response, atLeastOnce() ).setHeader( "Cache-Control", "no-store" );
    status = code.getValue();
    answer = out.toString();
    return JSON.readTree( answer );
  }

  private String sign( String body ) {
    return TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, NOW, String.format( "nonce-%012d", ++nonce ),
      body.getBytes( StandardCharsets.UTF_8 ) );
  }

  private JsonNode signedCall( String body ) throws Exception {
    return call( body, sign( body ) );
  }

  private void assertNothing( int expectedStatus ) {
    assertEquals( answer, expectedStatus, status );
    assertFalse( answer, answer.contains( "a step" ) );
  }

  @Test
  public void theLayoutIsSentOnlyWhenTheCallerDoesNotHaveIt() throws Exception {
    JsonNode a = signedCall( GOOD );
    assertEquals( 200, status );
    assertEquals( "a step", a.at( "/layout/nodes/0" ).asText() );
    JsonNode b = signedCall( GOOD.replace( "}", ",\"layoutId\":" + a.get( "layoutId" ) + "}" ) );
    assertFalse( b.has( "layout" ) );
    assertEquals( a.get( "layoutId" ), b.get( "layoutId" ) );
    assertTrue( signedCall( GOOD.replace( "}", ",\"layoutId\":\"another\"}" ) ).has( "layout" ) );
  }

  @Test
  public void aPathHasNamesAndCopies() throws Exception {
    signedCall( GOOD.replace( "}", ",\"path\":[{\"name\":\"Load.1 / x\",\"copy\":2}]}" ) );
    assertEquals( List.of( new SubRuns.Part( "Load.1 / x", 2 ) ), asked );
    assertEquals( "no_such_sub_run", signedCall( GOOD.replace( "}",
      ",\"path\":[{\"name\":\"a\",\"copy\":0},{\"name\":\"b\",\"copy\":0}]}" ) ).get( "error" ).asText() );
    assertNothing( 404 );
  }

  @Test
  public void unsignedReplayedAndAlteredCallsGetNothing() throws Exception {
    call( GOOD, null );
    assertNothing( 401 );
    String once = sign( GOOD );
    call( GOOD, once );
    assertEquals( 200, status );
    call( GOOD, once );
    assertNothing( 401 );
    call( GOOD, sign( GOOD.replace( "carte-1", "carte-2" ) ) );
    assertNothing( 401 );
  }

  @Test
  public void plainHttpIsRefusedUnlessAllowed() throws Exception {
    https = false;
    assertEquals( "http_refused", signedCall( GOOD ).get( "error" ).asText() );
    assertNothing( 403 );
    allowHttp = true;
    signedCall( GOOD );
    assertEquals( 200, status );
  }

  @Test
  public void anUnknownRunIs404AndABadBodyIs400() throws Exception {
    assertEquals( "not_found", signedCall( GOOD.replace( "carte-1", "nope" ) ).get( "error" ).asText() );
    assertNothing( 404 );
    String tooDeep = "{\"name\":\"a\",\"copy\":0},".repeat( TrayDetailsServlet.MAX_PATH ) + "{\"name\":\"a\",\"copy\":0}";
    for ( String bad : new String[] { "", "not json", "[]", GOOD.replace( "job", "script" ), "{\"kind\":\"job\"}",
      GOOD.replace( "}", ",\"path\":\"a\"}" ), GOOD.replace( "}", ",\"path\":[\"a\"]}" ),
      GOOD.replace( "}", ",\"path\":[{\"name\":\"a\"}]}" ), GOOD.replace( "}", ",\"path\":[{\"name\":\"a\",\"copy\":-1}]}" ),
      GOOD.replace( "}", ",\"path\":[" + tooDeep + "]}" ),
      GOOD.replace( "job", "trans" ).replace( "}", ",\"path\":[{\"name\":\"a\",\"copy\":0}]}" ) } ) {
      signedCall( bad );
      assertNothing( 400 );
    }
  }
}
