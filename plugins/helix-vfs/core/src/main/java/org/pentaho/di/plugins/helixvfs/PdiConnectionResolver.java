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
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Finds a {@code vfsc://<name>/...} connection in PDI's own connection store (Spoon, Pan, Kitchen, Carte). Whoever
 * runs PDI with that store may use its connections, as with every other PDI connection. The secrets are those PDI
 * decoded when it read the connection, with each reference ({@code ${MY_SECRET}}) resolved in the variables of whatever
 * opens the file; they are handed to the library for opening a client and not kept here.
 */
public final class PdiConnectionResolver implements VfsConnectionResolver {

  private static final Logger LOG = LoggerFactory.getLogger( PdiConnectionResolver.class );
  /** The connections whose earlier way of keeping secrets was reported, once each. */
  private static final Set<String> NOTIFIED = ConcurrentHashMap.newKeySet();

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
    if ( details.hasEarlierSecrets() && NOTIFIED.add( name ) ) {
      LOG.warn( "Cloud storage connection '{}' keeps its secrets as earlier versions of the plugin did. It still works;"
        + " open it and save it again (each secret as a variable, or typed in with PDI's AES password encoder on).", name );
    }
    try {
      return new ResolvedConnection( connection, SecretStorage.resolve( details.secretsMap(), variables( name, options ) ) );
    } catch ( IllegalStateException e ) {
      throw new VfsException.InvalidPath( "The connection is not complete: " + e.getMessage() );
    }
  }

  /**
   * The variables a connection's references resolve in: those of the latest lookup that opened the connection
   * ({@link VfscFileProvider} records them, because the library opens its client later, at the first file operation),
   * else those PDI put in the options, else PDI's default variables (kettle.properties, system properties).
   */
  static VariableSpace variables( String name, FileSystemOptions options ) {
    VariableSpace opener = name == null ? null : OPENERS.get( name );
    if ( opener != null ) {
      return opener;
    }
    Object space = options == null ? null : KettleGenericFileSystemConfigBuilder.getInstance().getVariableSpace( options );
    return space instanceof VariableSpace ? (VariableSpace) space : Variables.getADefaultVariableSpace();
  }

  /** The variables of the latest lookup of each connection. A file system's client opens once, with the first ones. */
  private static final Map<String, VariableSpace> OPENERS = new ConcurrentHashMap<>();

  /** Records the variables of a lookup of {@code vfsc://<name>/...}. */
  static void opened( String name, VariableSpace space ) {
    if ( name != null && space != null ) {
      OPENERS.put( name, space );
    }
  }
}
