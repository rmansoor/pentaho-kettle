/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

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
import org.pentaho.di.metastore.MetaStoreConst;
import org.pentaho.metastore.api.IMetaStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Finds a {@code vfsc://<name>/...} connection in PDI's own connection store (Spoon, Pan, Kitchen, Carte). Whoever
 * runs PDI with that store may use its connections, as with every other PDI connection. The secrets are those PDI
 * decoded when it read the connection, with each reference ({@code ${MY_SECRET}}) resolved in the variables of whatever
 * opens the file; they are handed to the library for opening a client and not kept here.
 *
 * <p>PDI's connection manager reads the names of the saved connections once, at its first lookup, and keeps them. A
 * PDI that runs for a long time (Carte, a Tray worker) would not see a connection saved after that until it restarts.
 * So when the manager doesn't know a name, the connection store is read for it directly (CWBA-1516). A connection found
 * that way is kept; a name that isn't there is remembered for {@link #UNKNOWN_FOR_MS}, so that a wrong name in a step
 * doesn't read the store for every row.
 */
public final class PdiConnectionResolver implements VfsConnectionResolver {

  private static final Logger LOG = LoggerFactory.getLogger( PdiConnectionResolver.class );
  /** The connections whose earlier way of keeping secrets was reported, once each. */
  private static final Set<String> NOTIFIED = ConcurrentHashMap.newKeySet();

  /** How long a name that is in no store is not looked for again. */
  static final long UNKNOWN_FOR_MS = 10_000L;

  private final Supplier<ConnectionManager> manager;
  /** PDI's default connection store: the one each run sets on the connection manager (ConnectionUtil). */
  private final Supplier<IMetaStore> store;
  /** Milliseconds, for the negative cache only. */
  private final LongSupplier clock;
  /** Connections the manager didn't know, as read from the store. */
  private final Map<String, CloudStorageDetails> late = new ConcurrentHashMap<>();
  /** Names in no store, and until when they are not looked for again. */
  private final Map<String, Long> unknownUntil = new ConcurrentHashMap<>();

  public PdiConnectionResolver() {
    this( ConnectionManager::getInstance );
  }

  PdiConnectionResolver( Supplier<ConnectionManager> manager ) {
    this( manager, MetaStoreConst::getDefaultMetastore, () -> System.nanoTime() / 1_000_000L );
  }

  PdiConnectionResolver( Supplier<ConnectionManager> manager, Supplier<IMetaStore> store, LongSupplier clock ) {
    this.manager = Objects.requireNonNull( manager );
    this.store = Objects.requireNonNull( store );
    this.clock = Objects.requireNonNull( clock );
  }

  @Override
  public ResolvedConnection resolve( String name, FileSystemOptions options ) throws VfsException {
    CloudStorageDetails details = find( name );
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

  /** The saved connection {@code name}: the manager's copy, else the store's (see the class comment). */
  CloudStorageDetails find( String name ) throws VfsException {
    ConnectionManager m = manager.get();
    ConnectionDetails found;
    try {
      found = m == null ? null : m.getConnectionDetails( CloudStorageDetails.TYPE, name );
    } catch ( RuntimeException e ) {
      // PDI without a metastore (its metastore locator plugin missing) fails inside the lookup with a
      // NullPointerException; say what is wrong instead.
      throw unreadable( e );
    }
    if ( found instanceof CloudStorageDetails ) {
      return (CloudStorageDetails) found;
    }
    CloudStorageDetails saved = m == null || name == null ? null : savedLater( m, name );
    if ( saved == null ) {
      throw new VfsException.NotFound( "There is no cloud storage connection with this name." );
    }
    return saved;
  }

  /** A connection saved after the manager read its names, from the store; {@code null} when there is none. */
  private CloudStorageDetails savedLater( ConnectionManager m, String name ) throws VfsException {
    CloudStorageDetails kept = late.get( name );
    if ( kept != null ) {
      return kept;
    }
    Long until = unknownUntil.get( name );
    if ( until != null && clock.getAsLong() < until ) {
      return null;
    }
    ConnectionDetails read;
    try {
      IMetaStore s = store.get();
      read = s == null ? null : m.getConnectionDetails( s, CloudStorageDetails.TYPE, name );
    } catch ( RuntimeException e ) {
      throw unreadable( e );
    }
    if ( !( read instanceof CloudStorageDetails ) ) {
      unknownUntil.put( name, clock.getAsLong() + UNKNOWN_FOR_MS );
      return null;
    }
    unknownUntil.remove( name );
    late.put( name, (CloudStorageDetails) read );
    LOG.info( "Cloud storage connection '{}' was saved after PDI first read its connections; read from the connection"
      + " store.", name );
    return (CloudStorageDetails) read;
  }

  /** The type only: the exception's text might name a path. */
  private static VfsException unreadable( RuntimeException e ) {
    return new VfsException.Unavailable( "PDI couldn't read its saved connections (" + e.getClass().getSimpleName()
      + "). Check that PDI's metastore locator plugin is installed." );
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
