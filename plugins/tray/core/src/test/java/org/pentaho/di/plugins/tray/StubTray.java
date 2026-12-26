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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** A Tray stand-in on a random local port that records every request and answers from swappable handlers. */
class StubTray implements AutoCloseable {

  static final ObjectMapper JSON = new ObjectMapper();

  /** One recorded request. */
  static final class Request {
    final String method;
    final String path;
    final String authorization;
    /** The X-Tray-Worker-Secret header, or null. */
    final String secret;
    final JsonNode body;
    /** The X-Tray-Signature header, or null (CWDI-209 event pushes). */
    String signature;
    /** The body as sent, for checking a signature. */
    byte[] raw;

    Request( String method, String path, String authorization, String secret, JsonNode body ) {
      this.secret = secret;
      this.method = method;
      this.path = path;
      this.authorization = authorization;
      this.body = body;
    }

    @Override
    public String toString() {
      return method + " " + path;
    }
  }

  /** A canned response. */
  static final class Reply {
    final int status;
    final String body;

    Reply( int status, String body ) {
      this.status = status;
      this.body = body;
    }
  }

  final List<Request> requests = new CopyOnWriteArrayList<>();
  /** The secret this stub issues on a first registration that sends none. */
  static final String ISSUED_SECRET = "issued-secret-0123456789abcdef";

  volatile Function<Request, Reply> onRegister = r -> new Reply( 200,
    "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\",\"leaseSeconds\":60,\"heartbeatSeconds\":50"
      + ( r.secret == null ? ",\"workerSecret\":\"" + ISSUED_SECRET + "\"" : "" ) + "}" );
  volatile Function<Request, Reply> onHeartbeat = r -> new Reply( 200,
    "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\",\"leaseSeconds\":60,\"heartbeatSeconds\":50,"
      + "\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
  volatile Function<Request, Reply> onDelete = r -> new Reply( 204, "" );
  /** CWDI-366: a plugin package download. */
  volatile Function<Request, Reply> onPackage = r -> new Reply( 404, "{\"error\":\"unknown_package\"}" );
  volatile Function<Request, Reply> onDrain = r -> new Reply( 200, "{\"workerId\":\"w1\",\"state\":\"DRAINING\"}" );
  volatile Function<Request, Reply> onEvents = r -> new Reply( 200,
    "{\"accepted\":" + ( r.body != null && r.body.has( "events" ) ? r.body.get( "events" ).size() : 0 ) + "}" );

  private final HttpServer server;

  StubTray() throws IOException {
    server = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    server.createContext( "/", this::handle );
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void handle( HttpExchange ex ) throws IOException {
    JsonNode body = null;
    byte[] bytes;
    try ( InputStream in = ex.getRequestBody() ) {
      bytes = in.readAllBytes();
      if ( bytes.length > 0 ) {
        body = JSON.readTree( bytes );
      }
    }
    Request req = new Request( ex.getRequestMethod(), ex.getRequestURI().getPath(),
      ex.getRequestHeaders().getFirst( "Authorization" ), ex.getRequestHeaders().getFirst( TrayClient.SECRET_HEADER ),
      body );
    req.signature = ex.getRequestHeaders().getFirst( TraySignature.HEADER );
    req.raw = bytes;
    requests.add( req );
    Reply reply;
    if ( req.method.equals( "POST" ) && req.path.equals( "/api/v1/workers" ) ) {
      reply = onRegister.apply( req );
    } else if ( req.method.equals( "PUT" ) && req.path.endsWith( "/heartbeat" ) ) {
      reply = onHeartbeat.apply( req );
    } else if ( req.method.equals( "DELETE" ) ) {
      reply = onDelete.apply( req );
    } else if ( req.method.equals( "POST" ) && req.path.endsWith( "/drain" ) ) {
      reply = onDrain.apply( req );
    } else if ( req.method.equals( "POST" ) && req.path.contains( "/events" ) ) {
      reply = onEvents.apply( req );
    } else if ( req.method.equals( "GET" ) && req.path.contains( "/plugin-packages/" ) ) {
      reply = onPackage.apply( req );
    } else {
      reply = new Reply( 404, "{\"error\":\"not_found\"}" );
    }
    byte[] out = reply.body.getBytes( StandardCharsets.UTF_8 );
    ex.getResponseHeaders().add( "Content-Type", "application/json" );
    ex.sendResponseHeaders( reply.status, reply.status == 204 ? -1 : out.length );
    if ( reply.status != 204 ) {
      try ( OutputStream os = ex.getResponseBody() ) {
        os.write( out );
      }
    }
    ex.close();
  }

  long count( String method, String pathSuffix ) {
    return requests.stream().filter( r -> r.method.equals( method ) && r.path.endsWith( pathSuffix ) ).count();
  }

  List<Request> heartbeats() {
    return requests.stream().filter( r -> r.path.endsWith( "/heartbeat" ) ).collect( java.util.stream.Collectors.toList() );
  }

  @Override
  public void close() {
    server.stop( 0 );
  }

  /** Polls until the condition holds or the timeout passes. */
  static boolean await( BooleanSupplier condition, long timeoutMs ) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos( timeoutMs );
    while ( System.nanoTime() < end ) {
      if ( condition.getAsBoolean() ) {
        return true;
      }
      Thread.sleep( 10 );
    }
    return condition.getAsBoolean();
  }
}
