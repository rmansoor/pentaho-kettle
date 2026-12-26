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
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.variables.Variables;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

  /**
   * The problems the provider sees in the details, before anything is saved or opened; empty when there are none.
   * References are checked as they resolve here (the dialog's variables); one that only the run sets, such as a
   * variable of the Load Secrets job entry, counts as given. A secret typed in is refused without the AES encoder.
   */
  public static List<String> problems( CloudStorageDetails details ) {
    VfsProvider provider = StorageTypes.of( details.getStorageType() ).orElse( null );
    if ( provider == null ) {
      return List.of( "Choose a storage type." );
    }
    if ( details.getContainer() == null || details.getContainer().isBlank() ) {
      return List.of( "The bucket or container is required." );
    }
    List<String> out = new ArrayList<>();
    List<String> typedIn = SecretStorage.typedIn( details.secretsMap() );
    if ( !typedIn.isEmpty() && !SecretStorage.aesEncoderOn() ) {
      out.add( SecretStorage.refusal( typedIn ) );
    }
    VariableSpace space = spaceOf( details );
    Map<String, String> checked = new LinkedHashMap<>();
    List<String> laterOnly = new ArrayList<>();
    details.secretsMap().forEach( ( name, value ) -> {
      String v = SecretStorage.isReference( value ) ? space.environmentSubstitute( value ) : value;
      if ( SecretStorage.isReference( v ) ) {
        laterOnly.add( name );
      } else {
        checked.put( name, v );
      }
    } );
    try {
      for ( String p : provider.problems( details.toVfsConnection(), checked ) ) {
        if ( laterOnly.stream().noneMatch( n -> p.startsWith( "'" + n + "' is required" ) ) ) {
          out.add( p );
        }
      }
    } catch ( VfsException | IllegalArgumentException e ) {
      out.add( e.getMessage() );
    }
    return out;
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
      try ( VfsClient client = provider.open( connection, SecretStorage.resolve( details.secretsMap(), spaceOf( details ) ) ) ) {
        client.probe();
      }
      return true;
    } catch ( IllegalStateException e ) {
      throw new KettleException( "The connection can't be tested here: " + e.getMessage() );
    } catch ( VfsException e ) {
      // the library's messages hold no secret
      throw new KettleException( e.getMessage() );
    }
  }

  /**
   * Called by PDI's connection manager before every save. Secrets kept the earlier way move into their own fields.
   * Without the AES encoder a secret typed in is not saved at all (the dialog refuses it first, see
   * {@link #problems}); the manager logs the reason and saves the rest.
   */
  @Override public CloudStorageDetails prepare( CloudStorageDetails details ) throws KettleException {
    Map<String, String> secrets = new LinkedHashMap<>( details.secretsMap() );
    List<String> dropped = new ArrayList<>();
    if ( !SecretStorage.aesEncoderOn() ) {
      for ( String name : SecretStorage.typedIn( secrets ) ) {
        secrets.remove( name );
        dropped.add( name );
      }
    }
    details.secretsMap( secrets );
    if ( !dropped.isEmpty() ) {
      throw new KettleException( "Cloud storage connection '" + details.getName() + "' was saved without "
        + String.join( ", ", dropped ) + ": " + SecretStorage.refusal( dropped ) );
    }
    return details;
  }

  private static VariableSpace spaceOf( CloudStorageDetails details ) {
    return details.getSpace() != null ? details.getSpace() : Variables.getADefaultVariableSpace();
  }
}
