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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Fetches a run's package from the Pentaho Server, inside Tray's start call: this worker signs which run and attempt it
 * was given, and the answer is encrypted for it. Redirects aren't followed; the claim goes to the server it was made for.
 */
final class ServerRunClaim {

  static final String AUDIENCE = "studio-pipelines-run-claim";
  static final String PATH = "/plugin/studio-pipelines/api/v1/worker/runs/";
  /** All tries together: Tray waits for the start call's answer. */
  static final Duration TIME = Duration.ofSeconds( 8 );
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

  /** The server can't be reached or is too busy: nothing is wrong with the run or this worker, and it may pass. */
  static class Unreachable extends Exception {
    private static final long serialVersionUID = 1L;

    Unreachable( String message ) {
      super( message );
    }
  }

  /**
   * The server is busy and said when to ask again (429 with Retry-After, CWDI-435): the server is fine, and so are the
   * run and this worker. Tray asks again after {@link #retryAfterSeconds()} and doesn't count it as unreachable.
   */
  static final class Busy extends Unreachable {
    private static final long serialVersionUID = 1L;
    private final int retryAfterSeconds;

    Busy( int retryAfterSeconds ) {
      super( "the Pentaho Server is busy; it asks to try again in " + retryAfterSeconds + " s" );
      this.retryAfterSeconds = retryAfterSeconds;
    }

    int retryAfterSeconds() {
      return retryAfterSeconds;
    }
  }

  /** When a busy server's Retry-After is missing or not a number of seconds. */
  static final int DEFAULT_RETRY_AFTER = 30;
  /** At most this long, whatever a server says. */
  static final int MAX_RETRY_AFTER = 300;

  private final HttpClient http;
  private final LongSupplier clock;
  private final Duration time;

  ServerRunClaim() {
    this( TrayCallGuard.SYSTEM_CLOCK, TIME );
  }

  ServerRunClaim( LongSupplier clock, Duration time ) {
    this.clock = clock;
    this.time = time;
    this.http = HttpClient.newBuilder().connectTimeout( time ).followRedirects( HttpClient.Redirect.NEVER )
      .version( HttpClient.Version.HTTP_1_1 ).build();
  }

  /**
   * @param servers the servers this worker is set up for; the one Tray names must be among them
   */
  ServerRunPackage fetch( TrayRunRequest asked, String workerId, WorkerRunKeys keys, List<String> servers )
    throws Unreachable, ServerRunPackage.Refused {
    String server = asked.serverUrl.replaceAll( "/+$", "" );
    if ( !servers.contains( server ) ) {
      throw new ServerRunPackage.Refused( "this worker isn't set up for that Pentaho Server; see pentaho_servers" );
    }
    URI uri = URI.create( server + PATH + asked.runId + "/claim" );
    long end = System.nanoTime() + time.toNanos();
    for ( int attempt = 1;; attempt++ ) {
      try {
        // A new claim each time: the server takes each one only once.
        String sealed = post( uri, sign( asked, workerId, keys ), end - System.nanoTime() );
        return ServerRunPackage.open( sealed, keys, asked, workerId, servers );
      } catch ( IOException e ) {
        // The answer may have been lost on the way. Once more, if there is time for it.
        if ( attempt == 2 || end - System.nanoTime() < time.toNanos() / 2 ) {
          throw new Unreachable( "the Pentaho Server can't be reached (" + e.getClass().getSimpleName() + ")" );
        }
      } catch ( Busy busy ) {
        // Wait as asked when that still fits in the time for the start call; otherwise Tray asks again later.
        long wait = TimeUnit.SECONDS.toNanos( busy.retryAfterSeconds() );
        if ( end - System.nanoTime() - wait < time.toNanos() / 4 ) {
          throw busy;
        }
        try {
          TimeUnit.NANOSECONDS.sleep( wait );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          throw busy;
        }
      }
    }
  }

  /** Retry-After in seconds, between 1 and {@link #MAX_RETRY_AFTER}; the default for a date or nothing. */
  static int retryAfter( String header ) {
    try {
      long seconds = Long.parseLong( header.trim() );
      return (int) Math.max( 1, Math.min( MAX_RETRY_AFTER, seconds ) );
    } catch ( NumberFormatException e ) {
      return DEFAULT_RETRY_AFTER;
    }
  }

  private String sign( TrayRunRequest asked, String workerId, WorkerRunKeys keys ) {
    Map<String, Object> header = new LinkedHashMap<>();
    header.put( "alg", "ES256" );
    header.put( "kid", keys.signingKeyId() );
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put( "aud", AUDIENCE );
    claims.put( "sub", asked.runId );
    claims.put( "attempt", asked.attempt );
    claims.put( "worker", workerId );
    claims.put( "iat", clock.getAsLong() );
    claims.put( "jti", UUID.randomUUID().toString() );
    try {
      String text = B64.encodeToString( JSON.writeValueAsBytes( header ) ) + "."
        + B64.encodeToString( JSON.writeValueAsBytes( claims ) );
      return text + "." + B64.encodeToString( keys.sign( text.getBytes( StandardCharsets.US_ASCII ) ) );
    } catch ( JsonProcessingException | GeneralSecurityException e ) {
      throw new IllegalStateException( "Couldn't sign the request for a run", e );
    }
  }

  private String post( URI uri, String claim, long nanos ) throws IOException, Unreachable, ServerRunPackage.Refused {
    HttpRequest request = HttpRequest.newBuilder( uri ).header( "Content-Type", "application/jwt" )
      .header( "Accept", "application/jose, application/json" ).POST( HttpRequest.BodyPublishers.ofString( claim ) ).build();
    AtomicReference<InputStream> open = new AtomicReference<>();
    CompletableFuture<HttpResponse<InputStream>> sent = http.sendAsync( request, HttpResponse.BodyHandlers.ofInputStream() );
    // The time limit covers reading the answer, too: a server that sends it drop by drop can't hold the start call.
    CompletableFuture<String> answer = sent.thenApplyAsync( response -> {
      int status = response.statusCode();
      try ( InputStream in = response.body() ) {
        open.set( in );
        return status + " " + ( status == 200
          ? new String( in.readNBytes( ServerRunPackage.MAX_SEALED + 1 ), StandardCharsets.US_ASCII )
          : response.headers().firstValue( "Retry-After" ).orElse( "" ) );
      } catch ( IOException e ) {
        throw new java.io.UncheckedIOException( e );
      }
    } );
    String text;
    try {
      text = answer.get( Math.max( 1, nanos ), TimeUnit.NANOSECONDS );
    } catch ( TimeoutException e ) {
      sent.cancel( true );
      close( open.get() );
      throw new Unreachable( "the Pentaho Server didn't answer in time" );
    } catch ( InterruptedException e ) {
      sent.cancel( true );
      close( open.get() );
      Thread.currentThread().interrupt();
      throw new Unreachable( "interrupted while asking the Pentaho Server" );
    } catch ( ExecutionException e ) {
      Throwable why = e.getCause() instanceof java.io.UncheckedIOException u ? u.getCause() : e.getCause();
      if ( why instanceof IOException io ) {
        throw io;
      }
      throw new Unreachable( "the Pentaho Server can't be asked (" + why.getClass().getSimpleName() + ")" );
    }
    int status = Integer.parseInt( text.substring( 0, text.indexOf( ' ' ) ) );
    if ( status == 200 ) {
      return text.substring( text.indexOf( ' ' ) + 1 );
    }
    if ( status == 429 ) {
      throw new Busy( retryAfter( text.substring( text.indexOf( ' ' ) + 1 ) ) );
    }
    if ( status >= 500 ) {
      throw new Unreachable( "the Pentaho Server is too busy or not ready (HTTP " + status + ")" );
    }
    // It gives every refusal the same answer; the reason is in its own log.
    throw new ServerRunPackage.Refused( "the Pentaho Server doesn't give this worker the run (HTTP " + status
      + "); its log says why" );
  }

  private static void close( InputStream in ) {
    if ( in != null ) {
      try {
        in.close();
      } catch ( IOException e ) {
        // given up already
      }
    }
  }
}
