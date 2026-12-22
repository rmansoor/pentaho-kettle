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

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.commons.ResolvedConnection;
import io.github.rmansoor.vfs.commons.VfsConnectionResolver;
import org.apache.commons.vfs2.FileSystemOptions;
import org.pentaho.platform.api.vfs.IVfsConnectionService;
import org.pentaho.platform.api.vfs.VfsConnectionSummary;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Finds a {@code vfsc://} connection among the server's VFS connections (Administration › VFS connections), as the
 * acting user: a connection that is not shared with the user is reported as absent, as the service does. No secret
 * comes back: the server keeps them, and {@link ServerStorage} reaches the storage through the service.
 */
final class ServerConnectionResolver implements VfsConnectionResolver {

  static final String SETTING_USER = "actingUser";

  private final Supplier<IVfsConnectionService> service;

  ServerConnectionResolver( Supplier<IVfsConnectionService> service ) {
    this.service = Objects.requireNonNull( service );
  }

  @Override
  public ResolvedConnection resolve( String name, FileSystemOptions options ) throws VfsException {
    String user = ActingUser.INSTANCE.of( options );
    if ( user == null ) {
      throw new VfsException.AccessDenied( ActingUserFileProvider.NO_USER );
    }
    IVfsConnectionService s = service.get();
    if ( s == null ) {
      throw new VfsException.Unavailable( "This server's VFS connections service is not running." );
    }
    Optional<VfsConnectionSummary> found = s.find( user, name );
    if ( found.isEmpty() ) {
      throw new VfsException.NotFound( "There is no cloud storage connection with this name that you may use." );
    }
    VfsConnection connection = new VfsConnection( ServerStorage.TYPE, name, found.get().id(), null, null,
      Map.of( SETTING_USER, user ) );
    return new ResolvedConnection( connection, Map.of() );
  }
}
