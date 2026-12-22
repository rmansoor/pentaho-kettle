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

package org.pentaho.di.plugins.helixvfs;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.commons.ResolvedConnection;
import io.github.rmansoor.vfs.commons.VfsConnectionResolver;
import org.apache.commons.vfs2.FileSystemOptions;
import org.pentaho.di.connections.ConnectionDetails;
import org.pentaho.di.connections.ConnectionManager;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Finds a {@code vfsc://<name>/...} connection in PDI's own connection store (Spoon, Pan, Kitchen, Carte). Whoever
 * runs PDI with that store may use its connections, as with every other PDI connection; the secrets are those PDI
 * decrypted when it read the connection, handed to the library for opening a client and not kept here.
 */
public final class PdiConnectionResolver implements VfsConnectionResolver {

  private final Supplier<ConnectionManager> manager;

  public PdiConnectionResolver() {
    this( ConnectionManager::getInstance );
  }

  PdiConnectionResolver( Supplier<ConnectionManager> manager ) {
    this.manager = Objects.requireNonNull( manager );
  }

  @Override
  public ResolvedConnection resolve( String name, FileSystemOptions options ) throws VfsException {
    ConnectionManager m = manager.get();
    ConnectionDetails found;
    try {
      found = m == null ? null : m.getConnectionDetails( CloudStorageDetails.TYPE, name );
    } catch ( RuntimeException e ) {
      // PDI without a metastore (its metastore locator plugin missing) fails inside the lookup with a
      // NullPointerException; say what is wrong instead. The type only: the text might name a path.
      throw new VfsException.Unavailable( "PDI couldn't read its saved connections (" + e.getClass().getSimpleName()
        + "). Check that PDI's metastore locator plugin is installed." );
    }
    if ( !( found instanceof CloudStorageDetails ) ) {
      throw new VfsException.NotFound( "There is no cloud storage connection with this name." );
    }
    CloudStorageDetails details = (CloudStorageDetails) found;
    if ( StorageTypes.of( details.getStorageType() ).isEmpty() ) {
      throw new VfsException.Unsupported( "The connection's storage type is not available in this PDI." );
    }
    VfsConnection connection;
    try {
      connection = details.toVfsConnection();
    } catch ( IllegalArgumentException | IllegalStateException e ) {
      // the library's and our own messages name the rule, never a secret
      throw new VfsException.InvalidPath( "The connection is not complete: " + e.getMessage() );
    }
    return new ResolvedConnection( connection, details.secretsMap() );
  }
}
