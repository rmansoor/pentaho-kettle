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

import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;
import io.github.rmansoor.vfs.commons.VfsConnectionFileProvider;
import io.github.rmansoor.vfs.commons.VfsConnectionResolver;
import org.apache.commons.logging.Log;
import org.apache.commons.vfs2.Capability;
import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemConfigBuilder;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.FileProvider;
import org.apache.commons.vfs2.provider.VfsComponent;
import org.apache.commons.vfs2.provider.VfsComponentContext;
import org.pentaho.di.plugins.helixvfs.grant.GrantStorage;
import org.pentaho.di.plugins.helixvfs.server.ServerMode;

import java.util.Collection;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * {@code vfsc://} in PDI. On a desktop, in Pan, Kitchen or a stand-alone Carte, a connection comes from PDI's metastore
 * (PR a). Inside a Helix server (CWBA-395 b) it comes from the server's VFS connections service instead, as the user
 * the pipeline runs for, and never from the metastore. Which one is decided on every lookup, because PDI starts inside
 * the server before the server has finished starting.
 */
public final class VfscFileProvider implements FileProvider, VfsComponent {

  private final FileProvider desktop;
  private final BooleanSupplier onServer;
  private final Function<VfsComponentContext, FileProvider> serverProvider;
  /** The worker runs' providers, one per run; null where there are none (tests of the other modes). */
  private final GrantStorage.Router workers;
  private volatile FileProvider server;
  private Log logger;
  private VfsComponentContext context;

  public VfscFileProvider( VfsConnectionResolver desktopResolver ) {
    this( new VfsConnectionFileProvider( desktopResolver, type -> StorageTypes.of( type ).map( MadeFolders::remembering ) ),
      ServerMode::active, ServerMode::provider,
      new GrantStorage.Router() );
  }

  VfscFileProvider( FileProvider desktop, BooleanSupplier onServer, Function<VfsComponentContext, FileProvider> serverProvider ) {
    this( desktop, onServer, serverProvider, null );
  }

  /** @param workers the providers of runs on a worker that carry a VFS grant (CWBA-741), one per run */
  VfscFileProvider( FileProvider desktop, BooleanSupplier onServer, Function<VfsComponentContext, FileProvider> serverProvider,
                    GrantStorage.Router workers ) {
    this.desktop = Objects.requireNonNull( desktop );
    this.onServer = Objects.requireNonNull( onServer );
    this.serverProvider = Objects.requireNonNull( serverProvider );
    this.workers = workers;
  }

  /**
   * Inside the server, the server's connections as the acting user; in a worker run with a VFS grant, the server's
   * connections through the grant, in the run's own provider and file system; otherwise (a desktop, a plain Carte) the
   * connections saved here.
   */
  private GrantStorage.Routed route( FileSystemOptions options ) throws FileSystemException {
    if ( !onServer.getAsBoolean() && workers != null ) {
      GrantStorage.Routed r = workers.route( options, this::setUp );
      if ( r != null ) {
        return r;
      }
    }
    return new GrantStorage.Routed( current(), withoutVariables( options ) );
  }

  /**
   * The options without the step's variables, which Kettle adds for vfsc (they carry a worker run's grant). commons-vfs
   * keys its file systems by the options, and the variables by their object: left in, each step and the
   * transformation would get file systems of their own, and a folder one of them made would be unknown to the others.
   */
  static FileSystemOptions withoutVariables( FileSystemOptions options ) {
    KettleGenericFileSystemConfigBuilder b = KettleGenericFileSystemConfigBuilder.getInstance();
    if ( options == null || b.getVariableSpace( options ) == null ) {
      return options;
    }
    FileSystemOptions copy = (FileSystemOptions) options.clone();
    b.setParameter( copy, "VariableSpace", (VariableSpace) null, "vfsc://" );
    return copy;
  }

  /** The provider for this lookup: the server's when PDI runs inside a started Helix server. */
  private FileProvider current() throws FileSystemException {
    if ( !onServer.getAsBoolean() ) {
      return desktop;
    }
    FileProvider s = server;
    if ( s == null ) {
      synchronized ( this ) {
        s = server;
        if ( s == null ) {
          s = serverProvider.apply( context );
          setUp( s );
          server = s;
        }
      }
    }
    return s;
  }

  private void setUp( FileProvider p ) throws FileSystemException {
    if ( p instanceof VfsComponent ) {
      VfsComponent c = (VfsComponent) p;
      c.setLogger( logger );
      c.setContext( context );
      c.init();
    }
  }

  @Override
  public FileObject findFile( FileObject baseFile, String uri, FileSystemOptions options ) throws FileSystemException {
    GrantStorage.Routed r = route( options );
    record( uri, options );
    return r.provider().findFile( baseFile, uri, r.options() );
  }

  /** Records the variables of whatever opens {@code uri}: a desktop connection's references resolve in them. */
  private static void record( String uri, FileSystemOptions options ) {
    Object space = options == null ? null : KettleGenericFileSystemConfigBuilder.getInstance().getVariableSpace( options );
    if ( space instanceof VariableSpace && uri != null ) {
      Matcher m = CONNECTION.matcher( uri );
      if ( m.find() ) {
        PdiConnectionResolver.opened( m.group( 1 ), (VariableSpace) space );
      }
    }
  }

  /** The connection's name in {@code vfsc://<name>/...}. */
  private static final Pattern CONNECTION = Pattern.compile( "^vfsc://([^/?#]+)" );

  @Override
  public FileObject createFileSystem( String scheme, FileObject file, FileSystemOptions options ) throws FileSystemException {
    GrantStorage.Routed r = route( options );
    record( file.getName().getURI(), options );
    return r.provider().createFileSystem( scheme, file, r.options() );
  }

  @Override
  public FileSystemConfigBuilder getConfigBuilder() {
    return desktop.getConfigBuilder();
  }

  @Override
  public Collection<Capability> getCapabilities() {
    return desktop.getCapabilities();
  }

  @Override
  public FileName parseUri( FileName root, String uri ) throws FileSystemException {
    return desktop.parseUri( root, uri );
  }

  @Override
  public void setLogger( Log logger ) {
    this.logger = logger;
    if ( desktop instanceof VfsComponent ) {
      ( (VfsComponent) desktop ).setLogger( logger );
    }
  }

  @Override
  public void setContext( VfsComponentContext context ) {
    this.context = context;
    if ( desktop instanceof VfsComponent ) {
      ( (VfsComponent) desktop ).setContext( context );
    }
  }

  @Override
  public void init() throws FileSystemException {
    if ( desktop instanceof VfsComponent ) {
      ( (VfsComponent) desktop ).init();
    }
  }

  @Override
  public void close() {
    if ( desktop instanceof VfsComponent ) {
      ( (VfsComponent) desktop ).close();
    }
    FileProvider s = server;
    if ( s instanceof VfsComponent ) {
      ( (VfsComponent) s ).close();
    }
    if ( workers != null ) {
      workers.close();
    }
  }
}
