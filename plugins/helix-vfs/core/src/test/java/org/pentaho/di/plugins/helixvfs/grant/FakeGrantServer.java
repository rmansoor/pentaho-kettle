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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.pentaho.helix.grants.GrantRequestVerifier;
import org.pentaho.helix.grants.GrantSignatures;
import org.pentaho.platform.api.vfs.IVfsConnectionService;
import org.pentaho.platform.api.vfs.VfsConnectionException;
import org.pentaho.platform.api.vfs.VfsConnectionSummary;
import org.pentaho.platform.api.vfs.VfsEntryInfo;
import org.pentaho.platform.api.vfs.VfsListing;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The server's side of a worker's vfsc calls (CWBA-741), for tests: the grant endpoints' bind, and the grant VFS endpoints
 * the helix-cloud-storage plugin will serve, on a real HTTP port. Like the real proxy, it checks the call's signature
 * by the key the grant is bound to, refuses connections outside the grant's scope or kept on the server, and calls
 * the server's {@link IVfsConnectionService} as the grant's owner.
 */
public final class FakeGrantServer implements AutoCloseable {

  private static final ObjectMapper JSON = new ObjectMapper();

  private record Grant( String owner, Set<String> scope, String kind ) {
  }

  private record Bound( Grant grant, PublicKey key ) {
  }

  private final IVfsConnectionService service;
  private final HttpServer http;
  private final Map<String, Grant> unbound = new ConcurrentHashMap<>();
  private final Map<String, Bound> bound = new ConcurrentHashMap<>();
  private final GrantRequestVerifier verifier = new GrantRequestVerifier();
  /** Connections kept on the server: never used from a worker. */
  public final Set<String> serverOnly = ConcurrentHashMap.newKeySet();
  /** Every call, as "METHOD path" (and the refusal's code, if any): never the grant or a signature. */
  public final List<String> calls = new CopyOnWriteArrayList<>();

  public FakeGrantServer( IVfsConnectionService service ) throws IOException {
    this.service = service;
    http = HttpServer.create( new InetSocketAddress( InetAddress.getLoopbackAddress(), 0 ), 0 );
    http.createContext( "/pentaho/", this::handle );
    http.start();
  }

  /** The server's base URL, as a run's HELIX_SERVER_URL. */
  public String url() {
    return "http://127.0.0.1:" + http.getAddress().getPort() + "/pentaho/";
  }

  /** Mints a VFS grant for a run of {@code owner}'s, covering these connection names. */
  public String mint( String owner, String... connections ) {
    String g = "grant-" + UUID.randomUUID();
    unbound.put( g, new Grant( owner, Set.of( connections ), "vfs" ) );
    return g;
  }

  /** Mints a grant of another kind (a connector grant): never good for VFS calls. */
  public String mintOtherKind( String owner, String... connections ) {
    String g = "grant-" + UUID.randomUUID();
    unbound.put( g, new Grant( owner, Set.of( connections ), "connector" ) );
    return g;
  }

  /** What a server restart does to grants: they are all gone. */
  public void restart() {
    unbound.clear();
    bound.clear();
  }

  public int bound() {
    return bound.size();
  }

  @Override
  public void close() {
    http.stop( 0 );
  }

  private void handle( HttpExchange x ) throws IOException {
    try ( x ) {
      String path = x.getRequestURI().getRawPath();
      String rel = path.substring( "/pentaho/".length() );
      byte[] body = "PUT".equals( x.getRequestMethod() ) ? null : x.getRequestBody().readAllBytes();
      if ( rel.equals( "api/grants/v1/bind" ) ) {
        bind( x, body );
      } else if ( rel.startsWith( GrantClient.BASE ) ) {
        runVfs( x, rel.substring( GrantClient.BASE.length() ), body );
      } else {
        answer( x, 404, refusal( "NOT_FOUND", "no such endpoint" ), "" );
      }
    } catch ( RuntimeException e ) {
      calls.add( "ERROR " + e );
      throw e;
    }
  }

  private void bind( HttpExchange x, byte[] body ) throws IOException {
    Grant g = unbound.remove( String.valueOf( x.getRequestHeaders().getFirst( GrantSignatures.GRANT_HEADER ) ) );
    if ( g == null ) {
      answer( x, 401, refusal( "GRANT", "This grant can't be used." ), "bind" );
      return;
    }
    PublicKey key = GrantSignatures.decodeKey( JSON.readTree( body ).path( "publicKey" ).asText() );
    String id = "g-" + UUID.randomUUID();
    bound.put( id, new Bound( g, key ) );
    ObjectNode a = JSON.createObjectNode();
    a.put( "grantId", id );
    answer( x, 200, a, "bind" );
  }

  private void runVfs( HttpExchange x, String op, byte[] body ) throws IOException {
    String m = x.getRequestMethod();
    Bound b = bound.get( String.valueOf( x.getRequestHeaders().getFirst( GrantSignatures.GRANT_ID_HEADER ) ) );
    if ( b == null ) {
      answer( x, 401, refusal( "GRANT", "This run's grant is no longer valid." ), op );
      return;
    }
    String hash;
    if ( "PUT".equals( m ) ) {
      String len = x.getRequestHeaders().getFirst( "Content-Length" );
      hash = GrantSignatures.unsigned( len == null ? -1 : Long.parseLong( len ) );
    } else {
      hash = GrantSignatures.bodyHash( body );
    }
    try {
      verifier.verify( b.key(), m, x.getRequestURI().getRawPath(), x.getRequestURI().getRawQuery(),
        x.getRequestHeaders().getFirst( GrantSignatures.SIGNATURE_HEADER ), hash );
    } catch ( GrantRequestVerifier.Refused e ) {
      answer( x, 401, refusal( "GRANT", "The call isn't signed by this run." ), op );
      return;
    }
    if ( !"vfs".equals( b.grant().kind() ) ) {
      answer( x, 403, refusal( "NOT_COVERED", "This grant doesn't cover VFS connections." ), op );
      return;
    }
    Map<String, String> q = query( x.getRequestURI().getRawQuery() );
    JsonNode req = "POST".equals( m ) ? JSON.readTree( body ) : null;
    String name = req != null ? req.path( "connection" ).asText() : q.get( "connection" );
    String file = req != null ? req.path( "path" ).asText( "" ) : q.getOrDefault( "path", "" );
    file = file.startsWith( "/" ) ? file.substring( 1 ) : file;
    if ( !b.grant().scope().contains( name ) ) {
      answer( x, 403, refusal( "NOT_COVERED", "This run's grant doesn't cover that connection." ), op );
      return;
    }
    if ( serverOnly.contains( name ) ) {
      answer( x, 403, refusal( "SERVER_ONLY", "This VFS connection is kept on the server only." ), op );
      return;
    }
    String owner = b.grant().owner();
    VfsConnectionSummary c = service.find( owner, name ).orElse( null );
    if ( c == null ) {
      answer( x, 404, refusal( "NOT_FOUND", "There is no VFS connection with this name that the run's owner may use." ), op );
      return;
    }
    try {
      switch ( m + " " + op ) {
        case "POST list" -> {
          VfsListing l = service.list( owner, c.id(), file, req.path( "glob" ).isTextual() ? req.get( "glob" ).asText() : null,
            req.path( "limit" ).asInt( 1000 ), req.path( "pageToken" ).isTextual() ? req.get( "pageToken" ).asText() : null );
          ObjectNode a = JSON.createObjectNode();
          ArrayNode es = a.putArray( "entries" );
          l.entries().forEach( e -> es.add( entry( e ) ) );
          if ( l.nextToken() != null ) {
            a.put( "nextToken", l.nextToken() );
          }
          answer( x, 200, a, op );
        }
        case "POST stat" -> answer( x, 200, entry( service.stat( owner, c.id(), file ) ), op );
        case "POST exists" -> {
          ObjectNode a = JSON.createObjectNode();
          a.put( "exists", service.exists( owner, c.id(), file ) );
          answer( x, 200, a, op );
        }
        case "POST mkdir" -> {
          service.mkdir( owner, c.id(), file );
          answer( x, 200, JSON.createObjectNode(), op );
        }
        case "POST delete" -> {
          service.delete( owner, c.id(), file );
          answer( x, 200, JSON.createObjectNode(), op );
        }
        case "POST probe" -> {
          service.list( owner, c.id(), "", null, 1, null );
          answer( x, 200, JSON.createObjectNode(), op );
        }
        case "GET read" -> {
          try ( InputStream in = service.read( owner, c.id(), file ) ) {
            calls.add( "GET read" );
            x.getResponseHeaders().set( "Content-Type", "application/octet-stream" );
            x.sendResponseHeaders( 200, 0 );
            try ( OutputStream out = x.getResponseBody() ) {
              in.transferTo( out );
            }
          }
        }
        case "PUT write" -> {
          String len = x.getRequestHeaders().getFirst( "Content-Length" );
          VfsEntryInfo e = service.write( owner, c.id(), file, x.getRequestBody(), len == null ? -1 : Long.parseLong( len ),
            q.get( "contentType" ), Boolean.parseBoolean( q.get( "overwrite" ) ) );
          answer( x, 200, entry( e ), op );
        }
        default -> answer( x, 404, refusal( "NOT_FOUND", "no such operation" ), op );
      }
    } catch ( VfsConnectionException e ) {
      int status = switch ( e.getKind() ) {
        case NOT_FOUND -> 404;
        case FORBIDDEN, STORAGE_DENIED -> 403;
        case ALREADY_EXISTS, NOT_EMPTY -> 409;
        case INVALID_PATH -> 400;
        case UNSUPPORTED -> 501;
        default -> 503;
      };
      answer( x, status, refusal( e.getKind().name(), e.getMessage() ), op );
    }
  }

  private static ObjectNode entry( VfsEntryInfo e ) {
    ObjectNode n = JSON.createObjectNode();
    n.put( "path", e.path() );
    n.put( "folder", e.folder() );
    if ( !e.folder() ) {
      n.put( "size", e.size() );
    }
    if ( e.modified() != null ) {
      n.put( "modified", e.modified().toEpochMilli() );
    }
    return n;
  }

  private static ObjectNode refusal( String code, String message ) {
    ObjectNode n = JSON.createObjectNode();
    n.put( "code", code );
    n.put( "message", message );
    return n;
  }

  private void answer( HttpExchange x, int status, JsonNode body, String op ) throws IOException {
    calls.add( x.getRequestMethod() + " " + op + ( status / 100 == 2 ? "" : " " + status + " " + body.path( "code" ).asText() ) );
    byte[] b = JSON.writeValueAsBytes( body );
    x.getResponseHeaders().set( "Content-Type", "application/json" );
    x.sendResponseHeaders( status, b.length );
    try ( OutputStream out = x.getResponseBody() ) {
      out.write( b );
    }
  }

  private static Map<String, String> query( String raw ) {
    Map<String, String> q = new HashMap<>();
    if ( raw != null ) {
      for ( String p : raw.split( "&" ) ) {
        int i = p.indexOf( '=' );
        if ( i > 0 ) {
          q.put( URLDecoder.decode( p.substring( 0, i ), StandardCharsets.UTF_8 ),
            URLDecoder.decode( p.substring( i + 1 ), StandardCharsets.UTF_8 ) );
        }
      }
    }
    return q;
  }

  /** Ends a run, as Kettle's run-end hook does: for lookups made outside a transformation. */
  public static void endRun( String runId ) {
    RunGrants.finished( runId );
  }

  /** Forgets every run a test left behind. */
  public static void forgetAllRuns() {
    RunGrants.clientsForTests( null );
  }
}
