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

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import org.pentaho.platform.api.vfs.IVfsConnectionService;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/** The server's VFS connections as a storage provider: every call goes to the service, as the acting user. */
final class ServerStorage implements VfsProvider {

  static final String TYPE = "helix-server";

  private final Supplier<IVfsConnectionService> service;

  ServerStorage( Supplier<IVfsConnectionService> service ) {
    this.service = Objects.requireNonNull( service );
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Helix server VFS connection";
  }

  @Override
  public List<VfsField> fields() {
    return List.of();
  }

  @Override
  public List<String> authMethods() {
    return List.of( "server" );
  }

  @Override
  public Set<Capability> capabilities() {
    // folders as the stores behind the service have them: treated as virtual, the safe assumption
    return Set.of();
  }

  @Override
  public VfsClient open( VfsConnection connection, Map<String, String> secrets ) throws VfsException {
    String user = connection.settings().get( ServerConnectionResolver.SETTING_USER );
    if ( user == null ) {
      throw new VfsException.AccessDenied( ActingUserFileProvider.NO_USER );
    }
    IVfsConnectionService s = service.get();
    if ( s == null ) {
      throw new VfsException.Unavailable( "This server's VFS connections service is not running." );
    }
    return org.pentaho.di.plugins.helixvfs.MadeFolders.remembering( new ServerClient( s, user, connection.container() ) );
  }
}
