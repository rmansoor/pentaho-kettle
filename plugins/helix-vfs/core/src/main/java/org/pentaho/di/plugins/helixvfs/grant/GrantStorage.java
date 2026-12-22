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
import org.apache.commons.vfs2.FileSystem;
import org.apache.commons.vfs2.FileSystemConfigBuilder;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.AbstractFileSystem;
import org.apache.commons.vfs2.provider.FileProvider;
import org.apache.commons.vfs2.provider.VfsComponent;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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

  /** A provider and the options to give it, for one run. */
  public record Routed( FileProvider provider, FileSystemOptions options ) {
  }

  /** What makes a provider ready for use (its logger, context and init), done once per provider. */
  public interface SetUp {
    void apply( FileProvider provider ) throws FileSystemException;
  }

  /**
   * The vfsc providers of the worker runs (CWBA-741): one per run, keyed by the run's id and grant, so no file system,
   * and no client, is ever shared by two runs. A file's options are replaced by options that hold only the run's key,
   * so every step of a run shares the run's file system (and what it knows of the folders made in it), and a run's
   * file systems are closed when the run ends.
   */
  public static final class Router {
    private final Map<String, FileProvider> providers = new ConcurrentHashMap<>();

    public Router() {
      RunGrants.onForget( this::closeRun );
    }

    /** The run's provider and options; null when the options are not a worker run's with a VFS grant. */
    public Routed route( FileSystemOptions options, SetUp setUp ) throws FileSystemException {
      Optional<String> key = RunGrants.register( RunGrants.variables( options ) );
      if ( key.isEmpty() ) {
        return null;
      }
      String k = key.get();
      FileProvider p = providers.get( k );
      if ( p == null ) {
        synchronized ( this ) {
          p = providers.get( k );
          if ( p == null ) {
            GrantStorage storage = new GrantStorage();
            p = new VfsConnectionFileProvider( new Resolver(),
              type -> TYPE.equals( type ) ? Optional.of( storage ) : Optional.empty() );
            setUp.apply( p );
            providers.put( k, p );
          }
        }
      }
      return new Routed( p, RunKey.INSTANCE.options( k ) );
    }

    /** How many runs have a provider here (for tests). */
    public int runs() {
      return providers.size();
    }

    private void closeRun( String key ) {
      FileProvider p = providers.remove( key );
      if ( p instanceof VfsComponent c ) {
        c.close();
      }
    }

    public void close() {
      providers.keySet().forEach( this::closeRun );
    }
  }

  /** The options of a worker run's file system: the run's key and nothing else. */
  static final class RunKey extends FileSystemConfigBuilder {
    static final RunKey INSTANCE = new RunKey();
    private static final String KEY = "runKey";

    private RunKey() {
      super( "helixvfs.grant." );
    }

    FileSystemOptions options( String key ) {
      FileSystemOptions o = new FileSystemOptions();
      setParam( o, KEY, key );
      return o;
    }

    String of( FileSystemOptions options ) {
      return options == null ? null : getString( options, KEY, null );
    }

    @Override
    protected Class<? extends FileSystem> getConfigClass() {
      return AbstractFileSystem.class;
    }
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
    return org.pentaho.di.plugins.helixvfs.MadeFolders.remembering( new GrantClient(
      RunGrants.client( run ).orElseThrow( () -> new VfsException.AccessDenied( GrantClient.GRANT_GONE ) ),
      HTTP, connection.container() ) );
  }

  /** A connection's name, in the run whose key the file system's options hold; the server decides what it is. */
  static final class Resolver implements VfsConnectionResolver {
    @Override
    public ResolvedConnection resolve( String name, FileSystemOptions options ) throws VfsException {
      String key = RunKey.INSTANCE.of( options );
      if ( key == null ) {
        throw new VfsException.AccessDenied( NO_GRANT );
      }
      return new ResolvedConnection( new VfsConnection( TYPE, name, name, null, null, Map.of( SETTING_RUN, key ) ), Map.of() );
    }
  }
}
