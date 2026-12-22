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
import static org.junit.Assert.assertNull;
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
import org.pentaho.di.core.logging.KettleLogStore;

/** trayStop and the signature itself (CWDI-217). */
public class TrayStopServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final long NOW = 1_765_500_000L;
  private final StringWriter out = new StringWriter();
  private final TraySignature signatures = new TraySignature();
  private final List<String> stopped = new ArrayList<>();
  private int status;
  private int nonce;

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  private TrayStopServlet servlet() {
    return new TrayStopServlet( ( kind, id ) -> "carte-1".equals( id ) && stopped.add( kind + " " + id ), signatures,
      () -> SECRET, () -> NOW );
  }

  private JsonNode call( String body, String signature ) throws Exception {
    HttpServletRequest request = mock( HttpServletRequest.class );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( "POST" );
    when( request.getRequestURI() ).thenReturn( "/kettle/trayStop/" );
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
    out.getBuffer().setLength( 0 );
    when( response.getWriter() ).thenReturn( new PrintWriter( out ) );
    servlet().doGet( request, response );
    org.mockito.ArgumentCaptor<Integer> code = org.mockito.ArgumentCaptor.forClass( Integer.class );
    verify( response ).setStatus( code.capture() );
    status = code.getValue();
    return JSON.readTree( out.toString() );
  }

  private JsonNode signedCall( String body ) throws Exception {
    return call( body, TraySignature.sign( TraySignature.key( SECRET ), "POST", "/kettle/trayStop/", NOW,
      String.format( "nonce-%012d", ++nonce ), body.getBytes( StandardCharsets.UTF_8 ) ) );
  }

  /** The same vector is in kettle-tray's CarteSignerTest, computed independently: both sides must agree. */
  @Test
  public void matchesTheSharedTestVector() {
    String header = TraySignature.sign( TraySignature.key( SECRET ), "POST", "/kettle/trayStop/", NOW,
      "nonce-000000000001", "{\"kind\":\"job\",\"carteId\":\"carte-1\"}".getBytes( StandardCharsets.UTF_8 ) );
    assertEquals( "v1 t=1765500000,n=nonce-000000000001,s=1CqZYBNi3nB5l4Fu8jmVdzmStivhTJDmOZkI_59Dj6o", header );
    assertNull( new TraySignature().verify( header, SECRET, "POST", "/kettle/trayStop/",
      "{\"kind\":\"job\",\"carteId\":\"carte-1\"}".getBytes( StandardCharsets.UTF_8 ), NOW + 30 ) );
  }

  @Test
  public void stopsTheRunTrayNames() throws Exception {
    JsonNode ok = signedCall( "{\"kind\":\"job\",\"carteId\":\"carte-1\"}" );
    assertEquals( 200, status );
    assertTrue( ok.get( "stopped" ).asBoolean() );
    assertEquals( List.of( "job carte-1" ), stopped );
  }

  @Test
  public void anUnknownRunIs404AndABadBodyIs400() throws Exception {
    assertEquals( "not_found", signedCall( "{\"kind\":\"trans\",\"carteId\":\"nope\"}" ).get( "error" ).asText() );
    assertEquals( 404, status );
    signedCall( "{\"kind\":\"script\",\"carteId\":\"carte-1\"}" );
    assertEquals( 400, status );
    signedCall( "not json" );
    assertEquals( 400, status );
    assertTrue( stopped.isEmpty() );
  }

  @Test
  public void anUnsignedCallStopsNothing() throws Exception {
    call( "{\"kind\":\"job\",\"carteId\":\"carte-1\"}", null );
    assertEquals( 401, status );
    assertTrue( stopped.isEmpty() );
  }
}
