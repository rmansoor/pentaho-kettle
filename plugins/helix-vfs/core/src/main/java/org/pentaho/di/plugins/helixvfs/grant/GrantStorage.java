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

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.ResolvedConnection;
import io.github.rmansoor.vfs.commons.VfsConnectionFileProvider;
import io.github.rmansoor.vfs.commons.VfsConnectionResolver;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.FileProvider;
import org.pentaho.di.core.variables.VariableSpace;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The storage of a {@code vfsc://} connection in a run on a Tray or Carte worker that carries a VFS grant (CWBA-741):
 * the server's connection of that name, reached through the server ({@link GrantClient}).
 */
public final class GrantStorage implements VfsProvider {

  static final String TYPE = "helix-grant";
  static final String SETTING_RUN = "run";
  static final String NO_GRANT = "This run has no grant for the server's VFS connections.";
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout( Duration.ofSeconds( 30 ) )
    .followRedirects( HttpClient.Redirect.NEVER ).build();

  /** Whether the options of a {@code vfsc} file are a worker run's that carries a VFS grant. */
  public static boolean applies( FileSystemOptions options ) {
    return RunGrants.carried( RunGrants.variables( options ) );
  }

  /** The file provider for such runs. */
  public static FileProvider provider() {
    GrantStorage storage = new GrantStorage();
    return new VfsConnectionFileProvider( new Resolver(),
      type -> TYPE.equals( type ) ? Optional.of( storage ) : Optional.empty() );
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Helix server VFS connection, through the run's grant";
  }

  @Override
  public List<VfsField> fields() {
    return List.of();
  }

  @Override
  public List<String> authMethods() {
    return List.of( "grant" );
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of();
  }

  @Override
  public VfsClient open( VfsConnection connection, Map<String, String> secrets ) throws VfsException {
    String run = connection.settings().get( SETTING_RUN );
    return new GrantClient( RunGrants.client( run ).orElseThrow( () -> new VfsException.AccessDenied( GrantClient.GRANT_GONE ) ),
      HTTP, connection.container() );
  }

  /** A connection's name, in the run the file's options belong to; the server decides what it is. */
  static final class Resolver implements VfsConnectionResolver {
    @Override
    public ResolvedConnection resolve( String name, FileSystemOptions options ) throws VfsException {
      VariableSpace variables = RunGrants.variables( options );
      String run = RunGrants.register( variables ).orElseThrow( () -> new VfsException.AccessDenied( NO_GRANT ) );
      return new ResolvedConnection( new VfsConnection( TYPE, name, name, null, null, Map.of( SETTING_RUN, run ) ), Map.of() );
    }
  }
}
