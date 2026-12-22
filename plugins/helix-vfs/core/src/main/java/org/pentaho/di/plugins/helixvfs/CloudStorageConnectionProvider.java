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

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsProvider;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.connections.ConnectionProvider;
import org.pentaho.di.core.exception.KettleException;

import java.util.List;

/**
 * The "Cloud storage (VFS)" type in PDI's connection manager. It is a plain connection type, not one of PDI's VFS
 * connection types: its files are named {@code vfsc://<name>/<path>} only, and {@code pvfs://} stays with PDI's own
 * connections.
 */
public class CloudStorageConnectionProvider implements ConnectionProvider<CloudStorageDetails> {

  public static final String NAME = "Cloud storage (VFS)";

  @Override public String getName() {
    return NAME;
  }

  @Override public String getKey() {
    return CloudStorageDetails.TYPE;
  }

  @Override public Class<CloudStorageDetails> getClassType() {
    return CloudStorageDetails.class;
  }

  @Override public List<String> getNames( ConnectionManager connectionManager ) {
    return connectionManager.getNamesByKey( getKey() );
  }

  @SuppressWarnings( "unchecked" )
  @Override public List<CloudStorageDetails> getConnectionDetails( ConnectionManager connectionManager ) {
    return (List<CloudStorageDetails>) connectionManager.getConnectionDetailsByScheme( getKey() );
  }

  @Override public List<String> getNames() {
    return getNames( ConnectionManager.getInstance() );
  }

  @Override public List<CloudStorageDetails> getConnectionDetails() {
    return getConnectionDetails( ConnectionManager.getInstance() );
  }

  /** The problems the provider sees in the details, before anything is saved or opened; empty when there are none. */
  public static List<String> problems( CloudStorageDetails details ) {
    VfsProvider provider = StorageTypes.of( details.getStorageType() ).orElse( null );
    if ( provider == null ) {
      return List.of( "Choose a storage type." );
    }
    if ( details.getContainer() == null || details.getContainer().isBlank() ) {
      return List.of( "The bucket or container is required." );
    }
    try {
      return provider.problems( details.toVfsConnection(), details.secretsMap() );
    } catch ( VfsException | IllegalArgumentException e ) {
      return List.of( e.getMessage() );
    }
  }

  /** "Test": opens a client with the connection's own credentials and asks the store whether it answers. */
  @Override public boolean test( CloudStorageDetails details ) throws KettleException {
    List<String> problems = problems( details );
    if ( !problems.isEmpty() ) {
      throw new KettleException( String.join( " ", problems ) );
    }
    try {
      VfsConnection connection = details.toVfsConnection();
      VfsProvider provider = StorageTypes.of( connection.type() ).orElseThrow();
      try ( VfsClient client = provider.open( connection, details.secretsMap() ) ) {
        client.probe();
      }
      return true;
    } catch ( VfsException e ) {
      // the library's messages hold no secret
      throw new KettleException( e.getMessage() );
    }
  }

  @Override public CloudStorageDetails prepare( CloudStorageDetails details ) {
    return details;
  }
}
