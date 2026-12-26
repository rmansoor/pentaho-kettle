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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpDelete;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.pentaho.di.core.util.HttpClientManager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * JSON over HTTP(S) to the three worker endpoints of the Tray API, authenticated with the registration token. Uses
 * Kettle's {@link HttpClientManager}, so the JVM trust store and proxy settings apply. Calls are bounded at 5 s to
 * connect and 10 s to read; deregistration at 3 s, so a dead Tray can't hold up shutdown.
 */
public class TrayClient {

  static final int CONNECT_TIMEOUT_MS = 5_000;
  static final int READ_TIMEOUT_MS = 10_000;
  static final int DEREGISTER_TIMEOUT_MS = 3_000;

  /** The lease Tray grants on registration. */
  public static final class Lease {
    public final String workerState;
    public final int leaseSeconds;
    public final int heartbeatSeconds;
    /** Set only when Tray issued a new secret for this worker; keep it and send it from now on. */
    public final String workerSecret;

    Lease( String workerState, int leaseSeconds, int heartbeatSeconds, String workerSecret ) {
      this.workerState = workerState;
      this.leaseSeconds = leaseSeconds;
      this.heartbeatSeconds = heartbeatSeconds;
      this.workerSecret = workerSecret;
    }
  }

  /** Tray's answer to a heartbeat. {@code desiredState} is null for a PENDING worker. */
  public static final class Ack {
    public final String workerState;
    public final String desiredState;
    public final int heartbeatSeconds;
    public final long acceptedSeq;
    /** CWDI-366: the plugins this worker should have, while it differs from its wanted set; null otherwise. */
    public final JsonNode plugins;

    Ack( String workerState, String desiredState, int heartbeatSeconds, long acceptedSeq ) {
      this( workerState, desiredState, heartbeatSeconds, acceptedSeq, null );
    }

    Ack( String workerState, String desiredState, int heartbeatSeconds, long acceptedSeq, JsonNode plugins ) {
      this.workerState = workerState;
      this.desiredState = desiredState;
      this.heartbeatSeconds = heartbeatSeconds;
      this.acceptedSeq = acceptedSeq;
      this.plugins = plugins;
    }
  }

  /** A call that failed. {@code status} is the HTTP status, or 0 when Tray couldn't be reached. */
  public static class TrayException extends Exception {
    private static final long serialVersionUID = 1L;
    private final int status;
    private final String errorCode;

    public TrayException( int status, String message, Throwable cause ) {
      this( status, null, message, cause );
    }

    public TrayException( int status, String errorCode, String message, Throwable cause ) {
      super( message, cause );
      this.status = status;
      this.errorCode = errorCode;
    }

    public int getStatus() {
      return status;
    }

    /** Tray's error code, e.g. {@code worker_secret_mismatch}, or null. */
    public String getErrorCode() {
      return errorCode;
    }

    /** Tray refused this worker's secret (403 worker_secret_required / worker_secret_mismatch). */
    public boolean isSecretRefused() {
      return status == 403 && errorCode != null && errorCode.startsWith( "worker_secret" );
    }

    /** A Tray from before CWDI-181 lets only an admin drain a worker, and says so with 403 {@code forbidden}. */
    public boolean isNotAllowed() {
      return status == 403 && "forbidden".equals( errorCode );
    }

    /** Tray doesn't know this worker (404): register again. */
    public boolean isUnknownWorker() {
      return status == 404;
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The worker's own secret (CWDI-182); the registration token alone can't act on an existing worker. */
  public static final String SECRET_HEADER = "X-Tray-Worker-Secret";

  private final String baseUrl;
  private final String token;
  private final String userAgent;
  private final CloseableHttpClient http;
  private final CloseableHttpClient shortHttp;

  public TrayClient( TrayConfig config, String pdiVersion ) {
    this( config.getUrl(), config.getToken(), pdiVersion,
      HttpClientManager.getInstance().createBuilder().setConnectionTimeout( CONNECT_TIMEOUT_MS )
        .setSocketTimeout( READ_TIMEOUT_MS ).build(),
      HttpClientManager.getInstance().createBuilder().setConnectionTimeout( DEREGISTER_TIMEOUT_MS )
        .setSocketTimeout( DEREGISTER_TIMEOUT_MS ).build() );
  }

  TrayClient( String baseUrl, String token, String pdiVersion, CloseableHttpClient http,
              CloseableHttpClient shortHttp ) {
    this.baseUrl = baseUrl + "/api/v1";
    this.token = token;
    this.userAgent = "Kettle-Carte/" + pdiVersion;
    this.http = http;
    this.shortHttp = shortHttp;
  }

  /** Registers; {@code secret} is this worker's secret, or null when it has none yet. */
  public Lease register( Map<String, Object> registration, String secret ) throws TrayException {
    HttpPost post = new HttpPost( baseUrl + "/workers" );
    post.setEntity( json( registration ) );
    JsonNode body = call( http, withSecret( post, secret ) );
    JsonNode issued = body.get( "workerSecret" );
    return new Lease( body.path( "workerState" ).asText( "ONLINE" ), body.path( "leaseSeconds" ).asInt( 60 ),
      body.path( "heartbeatSeconds" ).asInt( 0 ), issued == null || issued.isNull() ? null : issued.asText() );
  }

  public Ack heartbeat( String workerId, Map<String, Object> heartbeat, String secret ) throws TrayException {
    HttpPut put = new HttpPut( baseUrl + "/workers/" + encode( workerId ) + "/heartbeat" );
    put.setEntity( json( heartbeat ) );
    JsonNode body = call( http, withSecret( put, secret ) );
    JsonNode desired = body.get( "desiredState" );
    JsonNode plugins = body.get( "plugins" );
    return new Ack( body.path( "workerState" ).asText( null ),
      desired == null || desired.isNull() ? null : desired.asText(), body.path( "heartbeatSeconds" ).asInt( 0 ),
      body.path( "acceptedSeq" ).asLong( -1 ), plugins == null || plugins.isNull() ? null : plugins );
  }

  /**
   * Downloads a plugin package this worker's update needs (CWDI-366), with its secret, to {@code target}: at most
   * {@code maxBytes}. The path is built here from the SHA-256, never taken from Tray's answer.
   */
  public void downloadPluginPackage( String workerId, String sha256, java.nio.file.Path target, long maxBytes,
                                     String secret ) throws TrayException {
    if ( sha256 == null || !sha256.matches( "[0-9a-f]{64}" ) ) {
      throw new TrayException( 0, "not a SHA-256: " + sha256, null );
    }
    org.apache.http.client.methods.HttpGet get = new org.apache.http.client.methods.HttpGet(
      baseUrl + "/workers/" + encode( workerId ) + "/plugin-packages/" + sha256 );
    withSecret( get, secret );
    get.setHeader( "Authorization", "Bearer " + token );
    get.setHeader( "Accept", "application/octet-stream" );
    get.setHeader( "User-Agent", userAgent );
    try ( CloseableHttpResponse response = http.execute( get ) ) {
      int status = response.getStatusLine().getStatusCode();
      if ( status != 200 || response.getEntity() == null ) {
        String text = response.getEntity() == null ? "" : EntityUtils.toString( response.getEntity(),
          StandardCharsets.UTF_8 );
        throw new TrayException( status, errorCode( text ), "GET " + get.getURI().getPath() + " returned HTTP "
          + status + errorDetail( text ), null );
      }
      try ( java.io.InputStream in = response.getEntity().getContent();
            java.io.OutputStream out = java.nio.file.Files.newOutputStream( target ) ) {
        byte[] buf = new byte[ 65536 ];
        long total = 0;
        for ( int n; ( n = in.read( buf ) ) > 0; ) {
          total += n;
          if ( total > maxBytes ) {
            throw new TrayException( 0, "the plugin package " + sha256 + " is larger than Tray said", null );
          }
          out.write( buf, 0, n );
        }
      }
    } catch ( TrayException e ) {
      deleteQuietly( target );
      throw e;
    } catch ( IOException e ) {
      deleteQuietly( target );
      throw new TrayException( 0, "Tray at " + baseUrl + " is unreachable: " + e, e );
    }
  }

  private static void deleteQuietly( java.nio.file.Path f ) {
    try {
      java.nio.file.Files.deleteIfExists( f );
    } catch ( IOException ignored ) {
      // best effort
    }
  }

  /** This worker drains itself before it stops (CWDI-181), with the short timeout. */
  public void drain( String workerId, String secret ) throws TrayException {
    call( shortHttp, withSecret( new HttpPost( baseUrl + "/workers/" + encode( workerId ) + "/drain" ), secret ) );
  }

  /** Clean deregistration, with the short timeout. */
  public void deregister( String workerId, String secret ) throws TrayException {
    call( shortHttp, withSecret( new HttpDelete( baseUrl + "/workers/" + encode( workerId ) ), secret ) );
  }

  private static HttpRequestBase withSecret( HttpRequestBase request, String secret ) {
    if ( secret != null ) {
      request.setHeader( SECRET_HEADER, secret );
    }
    return request;
  }

  public void close() {
    closeQuietly( http );
    closeQuietly( shortHttp );
  }

  private JsonNode call( CloseableHttpClient client, HttpRequestBase request ) throws TrayException {
    request.setHeader( "Authorization", "Bearer " + token );
    request.setHeader( "Accept", "application/json" );
    request.setHeader( "User-Agent", userAgent );
    try ( CloseableHttpResponse response = client.execute( request ) ) {
      int status = response.getStatusLine().getStatusCode();
      String text = response.getEntity() == null ? "" : EntityUtils.toString( response.getEntity(),
        StandardCharsets.UTF_8 );
      if ( status < 200 || status >= 300 ) {
        throw new TrayException( status, errorCode( text ), request.getMethod() + " " + request.getURI().getPath()
          + " returned HTTP " + status + errorDetail( text ), null );
      }
      return text.isEmpty() ? JSON.createObjectNode() : JSON.readTree( text );
    } catch ( TrayException e ) {
      throw e;
    } catch ( IOException e ) {
      throw new TrayException( 0, "Tray at " + baseUrl + " is unreachable: " + e, e );
    }
  }

  private static String errorCode( String text ) {
    try {
      String code = JSON.readTree( text ).path( "error" ).asText( "" );
      return code.isEmpty() ? null : code;
    } catch ( IOException | RuntimeException e ) {
      return null;
    }
  }

  /** Tray errors look like {"error":"code","message":"..."}; show those, never a whole HTML page. */
  private static String errorDetail( String text ) {
    try {
      JsonNode err = JSON.readTree( text );
      String code = err.path( "error" ).asText( "" );
      String message = err.path( "message" ).asText( "" );
      if ( !code.isEmpty() || !message.isEmpty() ) {
        return " (" + code + ( message.isEmpty() ? "" : ": " + message ) + ")";
      }
    } catch ( IOException | RuntimeException e ) {
      // not JSON
    }
    return "";
  }

  private static StringEntity json( Map<String, Object> body ) {
    try {
      return new StringEntity( JSON.writeValueAsString( body ), ContentType.APPLICATION_JSON );
    } catch ( IOException e ) {
      throw new IllegalStateException( "Couldn't write a Tray request as JSON", e );
    }
  }

  private static String encode( String segment ) {
    return URLEncoder.encode( segment, StandardCharsets.UTF_8 ).replace( "+", "%20" );
  }

  private static void closeQuietly( CloseableHttpClient c ) {
    try {
      c.close();
    } catch ( IOException | RuntimeException e ) {
      // shutting down
    }
  }
}
