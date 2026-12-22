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
package org.pentaho.di.plugins.helixvfs.server;

import org.pentaho.platform.api.vfs.IVfsConnectionService;
import org.pentaho.platform.api.vfs.VfsAccess;
import org.pentaho.platform.api.vfs.VfsConnectionException;
import org.pentaho.platform.api.vfs.VfsConnectionException.Kind;
import org.pentaho.platform.api.vfs.VfsConnectionSummary;
import org.pentaho.platform.api.vfs.VfsEntryInfo;
import org.pentaho.platform.api.vfs.VfsListing;
import org.pentaho.platform.api.vfs.VfsOutputCheck;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A server VFS connections service in memory, for tests: one object store per connection (folders exist while
 * something is under them), shares per user, and every call checked against the user's shares at the time of the
 * call, as the real service does. It records each call as "user op path".
 */
public final class FakeConnectionService implements IVfsConnectionService {

  public final Map<String, Map<String, byte[]>> stores = new ConcurrentHashMap<>();
  public final Map<String, Map<String, Set<VfsAccess>>> shares = new ConcurrentHashMap<>();
  public final List<String> calls = new CopyOnWriteArrayList<>();

  /** Adds a connection; its id is "id-" + the name in lower case. */
  public String add( String name ) {
    String id = "id-" + name.toLowerCase();
    stores.put( id, new ConcurrentHashMap<>() );
    shares.put( id, new ConcurrentHashMap<>() );
    names.put( id, name );
    return id;
  }

  private final Map<String, String> names = new ConcurrentHashMap<>();

  public void share( String id, String user, VfsAccess... access ) {
    shares.get( id ).put( user, access.length == 0 ? EnumSet.noneOf( VfsAccess.class ) : EnumSet.of( access[ 0 ], access ) );
  }

  public void unshare( String id, String user ) {
    shares.get( id ).remove( user );
  }

  private Set<VfsAccess> access( String user, String id ) {
    Map<String, Set<VfsAccess>> s = shares.get( id );
    Set<VfsAccess> a = s == null ? null : s.get( user );
    return a == null ? Set.of() : a;
  }

  private Map<String, byte[]> need( String user, String id, VfsAccess what, String op, String path )
    throws VfsConnectionException {
    calls.add( user + " " + op + " " + path );
    Set<VfsAccess> a = access( user, id );
    if ( a.isEmpty() ) {
      throw new VfsConnectionException( Kind.NOT_FOUND, "There is no such connection." );
    }
    if ( !a.contains( what ) ) {
      throw new VfsConnectionException( Kind.FORBIDDEN, "You may not " + op + " in this connection." );
    }
    return stores.get( id );
  }

  private static String folderPrefix( String folder ) {
    return folder.isEmpty() ? "" : folder + "/";
  }

  @Override
  public List<VfsConnectionSummary> usable( String actingUser, VfsAccess needs ) {
    List<VfsConnectionSummary> out = new ArrayList<>();
    names.forEach( ( id, name ) -> {
      Set<VfsAccess> a = access( actingUser, id );
      if ( !a.isEmpty() && ( needs == null || a.contains( needs ) ) ) {
        out.add( new VfsConnectionSummary( id, name, "s3", a ) );
      }
    } );
    return out;
  }

  @Override
  public Optional<VfsConnectionSummary> find( String actingUser, String name ) {
    calls.add( actingUser + " find " + name );
    return names.entrySet().stream().filter( e -> e.getValue().equalsIgnoreCase( name ) )
      .filter( e -> !access( actingUser, e.getKey() ).isEmpty() ).findFirst()
      .map( e -> new VfsConnectionSummary( e.getKey(), e.getValue(), "s3", access( actingUser, e.getKey() ) ) );
  }

  @Override
  public Set<VfsAccess> accessOf( String actingUser, String connectionId ) {
    return access( actingUser, connectionId );
  }

  @Override
  public VfsListing list( String actingUser, String connectionId, String folder, String glob, int limit,
                          String pageToken ) throws VfsConnectionException {
    Map<String, byte[]> store = need( actingUser, connectionId, VfsAccess.READ, "list", folder );
    String p = folderPrefix( folder );
    TreeMap<String, VfsEntryInfo> children = new TreeMap<>();
    for ( Map.Entry<String, byte[]> e : store.entrySet() ) {
      if ( e.getKey().startsWith( p ) ) {
        String rest = e.getKey().substring( p.length() );
        int slash = rest.indexOf( '/' );
        String child = slash < 0 ? rest : rest.substring( 0, slash );
        children.put( child, slash < 0 ? file( e.getKey(), e.getValue() ) : new VfsEntryInfo( p + child, child, true, -1, null ) );
      }
    }
    if ( children.isEmpty() && !folder.isEmpty() ) {
      throw new VfsConnectionException( Kind.NOT_FOUND, "There is no such folder." );
    }
    return new VfsListing( new ArrayList<>( children.values() ), null );
  }

  private static VfsEntryInfo file( String path, byte[] content ) {
    return new VfsEntryInfo( path, path.substring( path.lastIndexOf( '/' ) + 1 ), false, content.length, Instant.EPOCH );
  }

  @Override
  public VfsEntryInfo stat( String actingUser, String connectionId, String path ) throws VfsConnectionException {
    Map<String, byte[]> store = need( actingUser, connectionId, VfsAccess.READ, "stat", path );
    byte[] content = store.get( path );
    if ( content != null ) {
      return file( path, content );
    }
    String p = folderPrefix( path );
    if ( path.isEmpty() || store.keySet().stream().anyMatch( k -> k.startsWith( p ) ) ) {
      return new VfsEntryInfo( path, path.substring( path.lastIndexOf( '/' ) + 1 ), true, -1, null );
    }
    throw new VfsConnectionException( Kind.NOT_FOUND, "There is nothing at this path." );
  }

  @Override
  public boolean exists( String actingUser, String connectionId, String path ) throws VfsConnectionException {
    try {
      stat( actingUser, connectionId, path );
      return true;
    } catch ( VfsConnectionException e ) {
      if ( e.getKind() == Kind.NOT_FOUND && !access( actingUser, connectionId ).isEmpty() ) {
        return false;
      }
      throw e;
    }
  }

  @Override
  public InputStream read( String actingUser, String connectionId, String file ) throws VfsConnectionException {
    byte[] content = need( actingUser, connectionId, VfsAccess.READ, "read", file ).get( file );
    if ( content == null ) {
      throw new VfsConnectionException( Kind.NOT_FOUND, "There is no such file." );
    }
    return new ByteArrayInputStream( content );
  }

  @Override
  public VfsEntryInfo write( String actingUser, String connectionId, String file, InputStream content, long length,
                             String contentType, boolean overwrite ) throws VfsConnectionException {
    Map<String, byte[]> store = need( actingUser, connectionId, VfsAccess.WRITE, "write", file );
    if ( !overwrite && store.containsKey( file ) ) {
      throw new VfsConnectionException( Kind.ALREADY_EXISTS, "A file is already there." );
    }
    try {
      byte[] bytes = content.readAllBytes();
      store.put( file, bytes );
      return file( file, bytes );
    } catch ( IOException e ) {
      throw new UncheckedIOException( e );
    }
  }

  @Override
  public void mkdir( String actingUser, String connectionId, String folder ) throws VfsConnectionException {
    need( actingUser, connectionId, VfsAccess.WRITE, "mkdir", folder );
  }

  @Override
  public void delete( String actingUser, String connectionId, String path ) throws VfsConnectionException {
    Map<String, byte[]> store = need( actingUser, connectionId, VfsAccess.WRITE, "delete", path );
    if ( store.remove( path ) == null ) {
      throw new VfsConnectionException( Kind.NOT_FOUND, "There is nothing at this path." );
    }
  }

  @Override
  public VfsOutputCheck checkOutput( String actingUser, String connectionId, String folder ) {
    throw new UnsupportedOperationException();
  }

  @Override
  public List<String> outputFolders( String actingUser, String connectionId, String folder ) {
    return Collections.emptyList();
  }

  @Override
  public boolean outputExists( String actingUser, String connectionId, String file ) {
    return false;
  }

  @Override
  public VfsEntryInfo writeOutput( String actingUser, String connectionId, String file, InputStream content, long length,
                                   String contentType, boolean overwrite, String schedule ) {
    throw new UnsupportedOperationException();
  }
}
