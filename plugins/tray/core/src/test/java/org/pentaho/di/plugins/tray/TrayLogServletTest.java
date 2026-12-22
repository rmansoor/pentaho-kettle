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
import java.util.Date;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.core.logging.LoggingBuffer;

/** trayLog (CWDI-230): who gets a run's log, and over what. */
public class TrayLogServletTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayLog/";
  private static final String GOOD = "{\"kind\":\"job\",\"carteId\":\"carte-1\"}";
  private static final long NOW = 1_765_500_000L;

  private final TraySignature signatures = new TraySignature();
  private final LoggingBuffer buffer = new LoggingBuffer( 0 );
  private boolean https = true;
  private boolean allowHttp;
  private String answer;
  private int status;
  private int nonce;

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  @Before
  public void aRunWithALine() {
    buffer.doAppend( new KettleLoggingEvent( new LogMessage( "the run's line", "channel-1", LogLevel.BASIC ),
      NOW * 1000, LogLevel.BASIC ) );
  }

  private JsonNode call( String body, String signature ) throws Exception {
    TrayLogServlet servlet = new TrayLogServlet(
      ( kind, id ) -> "job".equals( kind ) && "carte-1".equals( id )
        ? new TrayLogServlet.Run( "channel-1", new Date( NOW * 1000 ), true ) : null,
      new RunLogReader( buffer, RunLogReader.MAX_BYTES ), () -> allowHttp, signatures, () -> SECRET, () -> NOW );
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

  private void assertNoLog( int expectedStatus ) {
    assertEquals( expectedStatus, status );
    assertFalse( answer, answer.contains( "the run's line" ) );
  }

  @Test
  public void returnsTheRunsLog() throws Exception {
    JsonNode a = signedCall( GOOD );
    assertEquals( 200, status );
    assertTrue( a.get( "text" ).asText().endsWith( "the run's line\n" ) );
    assertEquals( buffer.getLastBufferLineNr() + 1, a.get( "nextLine" ).asInt() );
    assertFalse( a.get( "more" ).asBoolean() );
    assertTrue( a.get( "running" ).asBoolean() );

    JsonNode next = signedCall( "{\"kind\":\"job\",\"carteId\":\"carte-1\",\"fromLine\":" + a.get( "nextLine" ) + "}" );
    assertEquals( "", next.get( "text" ).asText() );
  }

  @Test
  public void unsignedReplayedAndAlteredCallsGetNoLog() throws Exception {
    call( GOOD, null );
    assertNoLog( 401 );
    String once = sign( GOOD );
    call( GOOD, once );
    assertEquals( 200, status );
    call( GOOD, once );
    assertNoLog( 401 );
    call( GOOD, sign( GOOD.replace( "carte-1", "carte-2" ) ) );
    assertNoLog( 401 );
  }

  @Test
  public void plainHttpIsRefusedUnlessAllowed() throws Exception {
    https = false;
    assertEquals( "http_refused", signedCall( GOOD ).get( "error" ).asText() );
    assertNoLog( 403 );
    allowHttp = true;
    signedCall( GOOD );
    assertEquals( 200, status );
  }

  @Test
  public void anUnknownRunIs404AndABadBodyIs400() throws Exception {
    assertEquals( "not_found", signedCall( GOOD.replace( "carte-1", "nope" ) ).get( "error" ).asText() );
    assertNoLog( 404 );
    for ( String bad : new String[] { "", "not json", "[]", GOOD.replace( "job", "script" ), "{\"kind\":\"job\"}",
      GOOD.replace( "}", ",\"fromLine\":-1}" ), GOOD.replace( "}", ",\"fromLine\":\"5\"}" ),
      GOOD.replace( "}", ",\"fromLine\":1.5}" ), GOOD.replace( "}", ",\"fromLine\":99999999999}" ) } ) {
      signedCall( bad );
      assertNoLog( 400 );
    }
  }
}
