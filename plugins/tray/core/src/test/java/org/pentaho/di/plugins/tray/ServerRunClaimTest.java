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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nimbusds.jose.CompressionAlgorithm;
import com.nimbusds.jose.EncryptionMethod;
import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWEObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.ECDHEncrypter;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Against the contract's example and a stub of the server. */
public class ServerRunClaimTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String RUN = "8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f";
  private static final String EXAMPLE_SERVER = "https://pentaho.example.com/pentaho";
  private static final long NOW = 1_797_585_000L;

  /** What the stub does with a claim. */
  private interface Answer {
    void to( HttpExchange x ) throws IOException;
  }

  private final List<String> claims = new CopyOnWriteArrayList<>();
  private final List<String> paths = new CopyOnWriteArrayList<>();
  private final List<Answer> answers = new CopyOnWriteArrayList<>();
  private HttpServer http;
  private String server;
  private JsonNode exampleKeys;
  private WorkerRunKeys keys;

  @Before
  public void setUp() throws Exception {
    exampleKeys = JSON.readTree( example( "worker-keys-for-tests-only.json" ) );
    keys = WorkerRunKeys.of( exampleKeys.get( "encryption" ), exampleKeys.get( "signing" ) );
    http = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
    http.setExecutor( java.util.concurrent.Executors.newCachedThreadPool( r -> {
      Thread t = new Thread( r );
      t.setDaemon( true );
      return t;
    } ) );
    http.createContext( "/", x -> {
      paths.add( x.getRequestMethod() + " " + x.getRequestURI() );
      claims.add( new String( x.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII ) );
      try ( x ) {
        answers.get( Math.min( claims.size(), answers.size() ) - 1 ).to( x );
      }
    } );
    http.start();
    server = "http://127.0.0.1:" + http.getAddress().getPort() + "/pentaho";
  }

  @After
  public void tearDown() {
    http.stop( 0 );
  }

  private static String example( String name ) throws IOException {
    try ( var in = ServerRunClaimTest.class.getResourceAsStream( "/server-run/" + name ) ) {
      return new String( in.readAllBytes(), StandardCharsets.UTF_8 ).trim();
    }
  }

  private static TrayRunRequest asked( String kind, int attempt, String server ) throws IOException {
    return TrayRunRequest.parse( JSON.readTree( "{\"trayJobId\":\"6f1c2d7e-0001-4a1b-8c2d-000000000001\",\"kind\":\""
      + kind + "\",\"source\":{\"type\":\"server\"},\"runId\":\"" + RUN + "\",\"attempt\":" + attempt
      + ",\"serverUrl\":\"" + server + "\"}" ) );
  }

  private static Answer status( int status, String body ) {
    return x -> {
      byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
      x.sendResponseHeaders( status, bytes.length == 0 ? -1 : bytes.length );
      x.getResponseBody().write( bytes );
    };
  }

  /** The example's package with some fields changed, sealed as the server does. */
  private String sealed( Map<String, Object> changes, int headerAttempt, boolean compressed ) throws Exception {
    ObjectNode content = (ObjectNode) JSON.readTree( example( "package.json" ) );
    content.put( "server", server );
    changes.forEach( ( k, v ) -> content.set( k, JSON.valueToTree( v ) ) );
    ECKey to = ECKey.parse( exampleKeys.get( "encryption" ).toString() ).toPublicJWK();
    JWEHeader.Builder header = new JWEHeader.Builder( JWEAlgorithm.ECDH_ES, EncryptionMethod.A256GCM ).keyID( to.getKeyID() )
      .contentType( "application/json" ).customParams( Map.of( "run", RUN, "attempt", headerAttempt ) );
    if ( compressed ) {
      header.compressionAlgorithm( CompressionAlgorithm.DEF );
    }
    JWEObject jwe = new JWEObject( header.build(), new Payload( JSON.writeValueAsBytes( content ) ) );
    jwe.encrypt( new ECDHEncrypter( to ) );
    return jwe.serialize();
  }

  private ServerRunPackage fetch() throws Exception {
    return new ServerRunClaim( () -> NOW, Duration.ofSeconds( 8 ) )
      .fetch( asked( "trans", 1, server + "/" ), "worker-1", keys, List.of( server ) );
  }

  private void refused( String fragment ) throws Exception {
    try {
      fetch();
      fail( "accepted" );
    } catch ( ServerRunPackage.Refused e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( fragment ) );
      assertNull( e.getCause() );
    }
  }

  @Test
  public void theContractsExampleOpens() throws Exception {
    ServerRunPackage p = ServerRunPackage.open( example( "package.jwe" ), keys, asked( "trans", 1, EXAMPLE_SERVER ),
      "worker-1", List.of( EXAMPLE_SERVER ) );
    assertEquals( JSON.readTree( example( "package.json" ) ).get( "pipelines" ), JSON.valueToTree( p.pipelines() ) );
    assertEquals( "/home/suzy/load.ktr", p.main() );
    assertEquals( 2, p.mask().size() );
    for ( String secret : p.mask() ) {
      assertFalse( p.toString().contains( secret ) );
    }
  }

  @Test
  public void theClaimSaysWhichRunAndIsSignedByThisWorker() throws Exception {
    answers.add( status( 200, sealed( Map.of(), 1, false ) ) );
    assertEquals( RUN, fetch().runId() );
    assertEquals( List.of( "POST /pentaho/plugin/studio-pipelines/api/v1/worker/runs/" + RUN + "/claim" ), paths );
    SignedJWT jwt = SignedJWT.parse( claims.get( 0 ) );
    SignedJWT model = SignedJWT.parse( example( "claim.jwt" ) );
    ECKey signing = ECKey.parse( exampleKeys.get( "signing" ).toString() );
    assertTrue( jwt.verify( new ECDSAVerifier( signing.toPublicJWK() ) ) );
    assertEquals( model.getHeader().toJSONObject(), jwt.getHeader().toJSONObject() );
    assertEquals( model.getJWTClaimsSet().getClaims().keySet(), jwt.getJWTClaimsSet().getClaims().keySet() );
    assertEquals( List.of( "studio-pipelines-run-claim" ), jwt.getJWTClaimsSet().getAudience() );
    assertEquals( RUN, jwt.getJWTClaimsSet().getSubject() );
    assertEquals( "worker-1", jwt.getJWTClaimsSet().getClaim( "worker" ) );
    assertEquals( 1L, jwt.getJWTClaimsSet().getClaim( "attempt" ) );
    assertEquals( NOW * 1000, jwt.getJWTClaimsSet().getIssueTime().getTime() );
  }

  @Test
  public void aServerThatIsntInTheWorkersOwnListIsNeverAsked() throws Exception {
    for ( String other : new String[] { "https://other.example/pentaho", server + "x", server + "/../other" } ) {
      try {
        new ServerRunClaim( () -> NOW, Duration.ofSeconds( 8 ) )
          .fetch( asked( "trans", 1, other ), "worker-1", keys, List.of( server ) );
        fail( other );
      } catch ( ServerRunPackage.Refused e ) {
        assertTrue( e.getMessage().contains( "pentaho_servers" ) );
      }
    }
    assertTrue( paths.isEmpty() );
  }

  @Test
  public void aPackageForAnythingElseIsRefused() throws Exception {
    Map<String, Map<String, Object>> wrong = Map.of(
      "another run, attempt or worker", Map.of( "workerId", "worker-2" ),
      "another kind", Map.of( "kind", "job" ),
      "isn't set up for", Map.of( "server", "https://other.example/pentaho" ),
      "isn't complete", Map.of( "main", "/home/suzy/missing.ktr" ),
      "doesn't know", Map.of( "version", 2 ) );
    for ( Map.Entry<String, Map<String, Object>> e : wrong.entrySet() ) {
      answers.clear();
      claims.clear();
      answers.add( status( 200, sealed( e.getValue(), 1, false ) ) );
      refused( e.getKey() );
    }
    for ( String field : new String[] { "runId", "attempt" } ) {
      answers.clear();
      claims.clear();
      answers.add( status( 200, sealed( Map.of( field, field.equals( "attempt" ) ? 2 : RUN.replace( '8', '9' ) ), 1, false ) ) );
      refused( "another run, attempt or worker" );
    }
    answers.clear();
    claims.clear();
    answers.add( status( 200, sealed( Map.of(), 2, false ) ) );
    refused( "another run, attempt or worker" );
  }

  @Test
  public void onlyTheAgreedEncryptionIsOpened() throws Exception {
    answers.add( status( 200, sealed( Map.of(), 1, true ) ) );
    refused( "the agreed way" );
    claims.clear();
    answers.clear();
    String good = sealed( Map.of(), 1, false );
    int dot = good.lastIndexOf( '.' );
    char c = good.charAt( dot - 5 );
    answers.add( status( 200, good.substring( 0, dot - 5 ) + ( c == 'A' ? 'B' : 'A' ) + good.substring( dot - 4 ) ) );
    refused( "can't be opened" );
    claims.clear();
    answers.clear();
    answers.add( status( 200, "{\"token\":\"plain\"}" ) );
    refused( "can't be opened" );
    claims.clear();
    answers.clear();
    answers.add( status( 200, "x".repeat( ServerRunPackage.MAX_SEALED + 10 ) ) );
    refused( "larger than" );
  }

  @Test
  public void aRefusalIsFinalAndARedirectIsntFollowed() throws Exception {
    answers.add( status( 404, "{\"error\":\"not_found\"}" ) );
    refused( "HTTP 404" );
    assertEquals( 1, claims.size() );
    claims.clear();
    answers.clear();
    answers.add( x -> {
      x.getResponseHeaders().add( "Location", server + "/elsewhere" );
      x.sendResponseHeaders( 307, -1 );
    } );
    refused( "HTTP 307" );
    assertEquals( 1, claims.size() );
  }

  /** The answer got lost: the server takes a second claim for the attempt, but never the same one twice. */
  @Test
  public void aLostAnswerIsAskedForOnceMoreWithANewClaim() throws Exception {
    answers.add( HttpExchange::close );
    answers.add( status( 200, sealed( Map.of(), 1, false ) ) );
    assertEquals( RUN, fetch().runId() );
    assertEquals( 2, claims.size() );
    assertNotEquals( SignedJWT.parse( claims.get( 0 ) ).getJWTClaimsSet().getJWTID(),
      SignedJWT.parse( claims.get( 1 ) ).getJWTClaimsSet().getJWTID() );
  }

  @Test
  public void aServerThatIsDownBusyOrSlowIsUnreachable() throws Exception {
    for ( int status : new int[] { 502, 503 } ) {
      answers.clear();
      claims.clear();
      answers.add( status( status, "" ) );
      unreachable( Duration.ofSeconds( 8 ) );
      assertEquals( 1, claims.size() );
    }
    answers.clear();
    claims.clear();
    answers.add( x -> { // drop by drop
      x.sendResponseHeaders( 200, 0 );
      try {
        for ( int i = 0; i < 100; i++ ) {
          x.getResponseBody().write( 'x' );
          x.getResponseBody().flush();
          Thread.sleep( 100 );
        }
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
      }
    } );
    long start = System.nanoTime();
    unreachable( Duration.ofMillis( 700 ) );
    assertTrue( Duration.ofNanos( System.nanoTime() - start ).toMillis() < 3000 );
    http.stop( 0 );
    unreachable( Duration.ofSeconds( 8 ) );
  }

  private static Answer busy( String retryAfter ) {
    return x -> {
      if ( retryAfter != null ) {
        x.getResponseHeaders().add( "Retry-After", retryAfter );
      }
      byte[] bytes = "{\"error\":\"busy\"}".getBytes( StandardCharsets.UTF_8 );
      x.sendResponseHeaders( 429, bytes.length );
      x.getResponseBody().write( bytes );
    };
  }

  /** CWDI-435: a busy server (429) is busy, not unreachable, and its Retry-After goes to Tray. */
  @Test
  public void aBusyServerSaysWhenToAskAgain() throws Exception {
    answers.add( busy( "40" ) );
    try {
      fetch();
      fail( "reached" );
    } catch ( ServerRunClaim.Busy e ) {
      assertEquals( 40, e.retryAfterSeconds() );
    }
    assertEquals( "no wait that doesn't fit in the start call's time", 1, claims.size() );
  }

  /** CWDI-435: a short Retry-After is waited for within the start call's time, with a new claim. */
  @Test
  public void aShortRetryAfterIsWaitedForAndAskedAgain() throws Exception {
    answers.add( busy( "1" ) );
    answers.add( status( 200, sealed( Map.of(), 1, false ) ) );
    assertEquals( RUN, fetch().runId() );
    assertEquals( 2, claims.size() );
    assertNotEquals( SignedJWT.parse( claims.get( 0 ) ).getJWTClaimsSet().getJWTID(),
      SignedJWT.parse( claims.get( 1 ) ).getJWTClaimsSet().getJWTID() );
  }

  @Test
  public void retryAfterIsSecondsWithinLimits() {
    assertEquals( 30, ServerRunClaim.retryAfter( "" ) );
    assertEquals( 30, ServerRunClaim.retryAfter( "Wed, 21 Oct 2026 07:28:00 GMT" ) );
    assertEquals( 1, ServerRunClaim.retryAfter( "0" ) );
    assertEquals( 300, ServerRunClaim.retryAfter( "86400" ) );
    assertEquals( 12, ServerRunClaim.retryAfter( " 12 " ) );
  }

  private void unreachable( Duration time ) throws Exception {
    try {
      new ServerRunClaim( () -> NOW, time ).fetch( asked( "trans", 1, server ), "worker-1", keys, List.of( server ) );
      fail( "reached" );
    } catch ( ServerRunClaim.Unreachable e ) {
      assertFalse( e.getMessage().contains( "null" ) );
    }
  }
}
