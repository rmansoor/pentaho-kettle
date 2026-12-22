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

import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import org.pentaho.platform.api.vfs.IVfsConnectionService;
import org.pentaho.platform.api.vfs.VfsConnectionException;
import org.pentaho.platform.api.vfs.VfsEntryInfo;
import org.pentaho.platform.api.vfs.VfsListing;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A storage client over the server's VFS connections service for one user and one connection. The service checks the
 * user's permissions on every call (a removed share or role stops the next call) and writes the audit line; this
 * client only translates.
 */
final class ServerClient implements VfsClient {

  private final IVfsConnectionService service;
  private final String user;
  private final String connectionId;

  ServerClient( IVfsConnectionService service, String user, String connectionId ) {
    this.service = Objects.requireNonNull( service );
    this.user = Objects.requireNonNull( user );
    this.connectionId = Objects.requireNonNull( connectionId );
  }

  @FunctionalInterface
  private interface Call<T> {
    T run() throws VfsConnectionException;
  }

  private static <T> T call( Call<T> c ) throws VfsException {
    try {
      return c.run();
    } catch ( VfsConnectionException e ) {
      throw translate( e );
    }
  }

  /** The service's messages hold no secret (its contract); they are passed on as they are. */
  static VfsException translate( VfsConnectionException e ) {
    String m = e.getMessage();
    switch ( e.getKind() ) {
      case NOT_FOUND:
        return new VfsException.NotFound( m );
      case FORBIDDEN:
      case STORAGE_DENIED:
        return new VfsException.AccessDenied( m );
      case ALREADY_EXISTS:
        return new VfsException.AlreadyExists( m );
      case INVALID_PATH:
        return new VfsException.InvalidPath( m );
      case NOT_EMPTY:
        return new VfsException.NotEmpty( m );
      case UNSUPPORTED:
        return new VfsException.Unsupported( m );
      case UNAVAILABLE:
      default:
        return new VfsException.Unavailable( m );
    }
  }

  static VfsEntry entry( VfsEntryInfo info ) throws VfsException {
    VfsPath path = info.path() == null || info.path().isEmpty() ? VfsPath.ROOT : VfsPath.of( info.path() );
    return info.folder() ? VfsEntry.folder( path )
      : VfsEntry.file( path, info.size() < 0 ? VfsEntry.UNKNOWN_SIZE : info.size(), info.modified() );
  }

  @Override
  public Page list( VfsPath folder, String glob, int limit, String pageToken ) throws VfsException {
    VfsListing listing = call( () -> service.list( user, connectionId, folder.toString(), glob, limit, pageToken ) );
    List<VfsEntry> entries = new ArrayList<>( listing.entries().size() );
    for ( VfsEntryInfo info : listing.entries() ) {
      entries.add( entry( info ) );
    }
    return new Page( entries, listing.nextToken() );
  }

  @Override
  public VfsEntry stat( VfsPath path ) throws VfsException {
    return entry( call( () -> service.stat( user, connectionId, path.toString() ) ) );
  }

  @Override
  public boolean exists( VfsPath path ) throws VfsException {
    return call( () -> service.exists( user, connectionId, path.toString() ) );
  }

  @Override
  public InputStream read( VfsPath file ) throws VfsException {
    return call( () -> service.read( user, connectionId, file.toString() ) );
  }

  @Override
  public VfsEntry write( VfsPath file, InputStream in, long length, String contentType, boolean overwrite )
    throws VfsException {
    return entry( call( () -> service.write( user, connectionId, file.toString(), in, length, contentType, overwrite ) ) );
  }

  @Override
  public void mkdir( VfsPath folder ) throws VfsException {
    call( () -> {
      service.mkdir( user, connectionId, folder.toString() );
      return null;
    } );
  }

  @Override
  public void delete( VfsPath path ) throws VfsException {
    call( () -> {
      service.delete( user, connectionId, path.toString() );
      return null;
    } );
  }

  @Override
  public void probe() throws VfsException {
    if ( service.accessOf( user, connectionId ).isEmpty() ) {
      throw new VfsException.NotFound( "There is no cloud storage connection with this name that you may use." );
    }
  }

  @Override
  public void close() {
    // the service owns the storage clients
  }
}
