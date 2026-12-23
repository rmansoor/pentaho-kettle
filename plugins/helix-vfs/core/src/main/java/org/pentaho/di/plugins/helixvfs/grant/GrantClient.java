/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/
package org.pentaho.di.plugins.helixvfs.grant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import org.pentaho.helix.grants.GrantSignatures;
import org.pentaho.helix.grants.RunGrantClient;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A server VFS connection used from a worker run (CWBA-741): every call goes to the server's run grant VFS endpoints (/api/grants/v1/vfs/), signed
 * with the run's grant, and the server does the storage call as the run's owner. No storage secret reaches the worker.
 *
 * <p>The protocol, which the server's proxy in the helix-cloud-storage plugin answers:
 * <ul>
 *   <li>{@code POST <base>list|stat|exists|mkdir|delete|probe} with a JSON body
 *       {@code {connection, path, glob?, limit?, pageToken?}}, signed with the body's hash;</li>
 *   <li>{@code GET <base>read?connection=&path=}, the file's bytes streamed back;</li>
 *   <li>{@code PUT <base>write?connection=&path=&overwrite=&contentType=}, the bytes streamed up and signed as
 *       {@code UNSIGNED-PAYLOAD} with their length (or chunked);</li>
 *   <li>an entry is {@code {path, folder, size, modified}} (modified in epoch milliseconds, or null);</li>
 *   <li>a refusal is {@code {code, message}}; its message is the server's, safe to show.</li>
 * </ul>
 */
final class GrantClient implements VfsClient {

  /** The VFS endpoints of the server's run grants (CWBA-741), under the server's base URL. */
  static final String BASE = "api/grants/v1/vfs/";
  static final String GRANT_GONE = "This run's grant for VFS connections is no longer valid (the run ended, or the server"
    + " restarted); run it again.";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Duration TIMEOUT = Duration.ofMinutes( 10 );

  private final RunGrantClient grant;
  private final HttpClient http;
  private final String connection;

  GrantClient( RunGrantClient grant, HttpClient http, String connection ) {
    this.grant = Objects.requireNonNull( grant );
    this.http = Objects.requireNonNull( http );
    this.connection = Objects.requireNonNull( connection );
  }

  private ObjectNode body( VfsPath path ) {
    ObjectNode b = JSON.createObjectNode();
    b.put( "connection", connection );
    b.put( "path", path.toString() );
    return b;
  }

  private JsonNode post( String op, ObjectNode body ) throws VfsException {
    HttpResponse<String> res;
    try {
      res = grant.post( BASE + op, JSON.writeValueAsBytes( body ) );
    } catch ( RunGrantClient.Refused e ) {
      throw refusal( e.status(), e.code(), e.getMessage() );
    } catch ( IOException e ) {
      throw unreachable( e );
    }
    if ( res.statusCode() / 100 != 2 ) {
      JsonNode a = parse( res.body() );
      throw refusal( res.statusCode(), text( a, "code" ), text( a, "message" ) );
    }
    return parse( res.body() );
  }

  private URI uri( String op, String query ) {
    return grant.server().resolve( BASE + op + "?" + query );
  }

  private static String q( String name, String value ) {
    return name + "=" + URLEncoder.encode( value, StandardCharsets.UTF_8 ).replace( "+", "%20" );
  }

  @Override
  public Page list( VfsPath folder, String glob, int limit, String pageToken ) throws VfsException {
    ObjectNode b = body( folder );
    if ( glob != null ) {
      b.put( "glob", glob );
    }
    b.put( "limit", Page.limit( limit ) );
    if ( pageToken != null ) {
      b.put( "pageToken", pageToken );
    }
    JsonNode a = post( "list", b );
    List<VfsEntry> entries = new ArrayList<>();
    if ( a != null && a.path( "entries" ).isArray() ) {
      for ( JsonNode e : a.get( "entries" ) ) {
        entries.add( entry( e ) );
      }
    }
    return new Page( entries, a == null ? null : text( a, "nextToken" ) );
  }

  @Override
  public VfsEntry stat( VfsPath path ) throws VfsException {
    return entry( post( "stat", body( path ) ) );
  }

  @Override
  public boolean exists( VfsPath path ) throws VfsException {
    JsonNode a = post( "exists", body( path ) );
    return a != null && a.path( "exists" ).asBoolean( false );
  }

  @Override
  public InputStream read( VfsPath file ) throws VfsException {
    URI u = uri( "read", q( "connection", connection ) + "&" + q( "path", file.toString() ) );
    HttpResponse<InputStream> res;
    try {
      HttpRequest req = grant.sign( HttpRequest.newBuilder( u ).timeout( TIMEOUT ).GET(), "GET", u,
        GrantSignatures.bodyHash( new byte[ 0 ] ) ).build();
      res = http.send( req, HttpResponse.BodyHandlers.ofInputStream() );
    } catch ( RunGrantClient.Refused e ) {
      throw refusal( e.status(), e.code(), e.getMessage() );
    } catch ( IOException e ) {
      throw unreachable( e );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new VfsException.Unavailable( "interrupted" );
    }
    if ( res.statusCode() == 200 ) {
      return res.body();
    }
    throw failed( res );
  }

  @Override
  public VfsEntry write( VfsPath file, InputStream in, long length, String contentType, boolean overwrite )
    throws VfsException {
    String query = q( "connection", connection ) + "&" + q( "path", file.toString() ) + "&overwrite=" + overwrite
      + ( contentType == null ? "" : "&" + q( "contentType", contentType ) );
    URI u = uri( "write", query );
    // an empty file (Kettle makes the file before writing it) has no body; the HTTP client refuses a length of 0
    HttpRequest.BodyPublisher pub = length == 0 ? HttpRequest.BodyPublishers.ofByteArray( new byte[ 0 ] )
      : length > 0 ? HttpRequest.BodyPublishers.fromPublisher( HttpRequest.BodyPublishers.ofInputStream( () -> in ), length )
      : HttpRequest.BodyPublishers.ofInputStream( () -> in );
    HttpResponse<InputStream> res;
    try {
      HttpRequest req = grant.sign( HttpRequest.newBuilder( u ).timeout( TIMEOUT ).PUT( pub )
        .header( "Content-Type", "application/octet-stream" ), "PUT", u, GrantSignatures.unsigned( length ) ).build();
      res = http.send( req, HttpResponse.BodyHandlers.ofInputStream() );
    } catch ( RunGrantClient.Refused e ) {
      throw refusal( e.status(), e.code(), e.getMessage() );
    } catch ( IOException e ) {
      throw unreachable( e );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      throw new VfsException.Unavailable( "interrupted" );
    }
    if ( res.statusCode() / 100 == 2 ) {
      try ( InputStream b = res.body() ) {
        return entry( JSON.readTree( b ) );
      } catch ( IOException e ) {
        throw new VfsException.Unavailable( "the server's answer can't be read" );
      }
    }
    throw failed( res );
  }

  @Override
  public void mkdir( VfsPath folder ) throws VfsException {
    post( "mkdir", body( folder ) );
  }

  @Override
  public void delete( VfsPath path ) throws VfsException {
    post( "delete", body( path ) );
  }

  @Override
  public void probe() throws VfsException {
    ObjectNode b = JSON.createObjectNode();
    b.put( "connection", connection );
    post( "probe", b );
  }

  @Override
  public void close() {
    // the run's grant client stays with the run (RunGrants)
  }

  private static VfsException failed( HttpResponse<InputStream> res ) {
    JsonNode a;
    try ( InputStream b = res.body() ) {
      a = JSON.readTree( b.readNBytes( 64 * 1024 ) );
    } catch ( IOException | RuntimeException e ) {
      a = null;
    }
    return refusal( res.statusCode(), text( a, "code" ), text( a, "message" ) );
  }

  static VfsEntry entry( JsonNode e ) throws VfsException {
    if ( e == null || !e.isObject() ) {
      throw new VfsException.Unavailable( "the server's answer can't be read" );
    }
    String p = text( e, "path" );
    VfsPath path = p == null || p.isEmpty() ? VfsPath.ROOT : VfsPath.of( p );
    if ( e.path( "folder" ).asBoolean( false ) ) {
      return VfsEntry.folder( path );
    }
    long size = e.path( "size" ).isNumber() ? e.get( "size" ).asLong() : VfsEntry.UNKNOWN_SIZE;
    Instant modified = e.path( "modified" ).isNumber() ? Instant.ofEpochMilli( e.get( "modified" ).asLong() ) : null;
    return VfsEntry.file( path, size < 0 ? VfsEntry.UNKNOWN_SIZE : size, modified );
  }

  /** What a refusal means here; the server's message is safe to show, and nothing else is added to it. */
  static VfsException refusal( int status, String code, String message ) {
    String m = message != null ? message : "the server answered " + status;
    if ( status == 401 || "GRANT".equals( code ) ) {
      return new VfsException.AccessDenied( GRANT_GONE );
    }
    if ( "SERVER_ONLY".equals( code ) ) {
      return new VfsException.AccessDenied( message != null ? message
        : "This VFS connection is kept on the server only; runs on workers can't use it." );
    }
    switch ( status ) {
      case 400:
        return new VfsException.InvalidPath( m );
      case 403:
        return new VfsException.AccessDenied( m );
      case 404:
        return new VfsException.NotFound( m );
      case 409:
        return "NOT_EMPTY".equals( code ) ? new VfsException.NotEmpty( m ) : new VfsException.AlreadyExists( m );
      case 501:
        return new VfsException.Unsupported( m );
      default:
        return new VfsException.Unavailable( m );
    }
  }

  private static VfsException unreachable( IOException e ) {
    return new VfsException.Unavailable( "The Helix server can't be reached for this run's VFS connection." );
  }

  private static JsonNode parse( String body ) {
    try {
      return body == null || body.isBlank() ? null : JSON.readTree( body );
    } catch ( IOException e ) {
      return null;
    }
  }

  private static String text( JsonNode a, String field ) {
    return a != null && a.path( field ).isTextual() ? a.get( field ).asText() : null;
  }

  @Override
  public String toString() {
    return "GrantClient[" + connection + "]";
  }
}
