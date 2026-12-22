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
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
  private final Predicate<FileSystemOptions> workerRun;
  private final Supplier<FileProvider> workerProvider;
  private volatile FileProvider server;
  private volatile FileProvider worker;
  private Log logger;
  private VfsComponentContext context;

  public VfscFileProvider( VfsConnectionResolver desktopResolver ) {
    this( new VfsConnectionFileProvider( desktopResolver, StorageTypes::of ), ServerMode::active, ServerMode::provider,
      GrantStorage::applies, GrantStorage::provider );
  }

  VfscFileProvider( FileProvider desktop, BooleanSupplier onServer, Function<VfsComponentContext, FileProvider> serverProvider ) {
    this( desktop, onServer, serverProvider, options -> false, () -> null );
  }

  /**
   * @param workerRun      whether a file's options are those of a run on a worker that carries a VFS grant (CWBA-741)
   * @param workerProvider the provider for such runs: the server's connections, through the run's grant
   */
  VfscFileProvider( FileProvider desktop, BooleanSupplier onServer, Function<VfsComponentContext, FileProvider> serverProvider,
                    Predicate<FileSystemOptions> workerRun, Supplier<FileProvider> workerProvider ) {
    this.desktop = Objects.requireNonNull( desktop );
    this.onServer = Objects.requireNonNull( onServer );
    this.serverProvider = Objects.requireNonNull( serverProvider );
    this.workerRun = Objects.requireNonNull( workerRun );
    this.workerProvider = Objects.requireNonNull( workerProvider );
  }

  /**
   * Inside the server, the server's connections as the acting user; in a worker run with a VFS grant, the server's
   * connections through the grant; otherwise (a desktop, a plain Carte) the connections saved here.
   */
  private FileProvider current( FileSystemOptions options ) throws FileSystemException {
    if ( !onServer.getAsBoolean() && workerRun.test( options ) ) {
      FileProvider w = worker;
      if ( w == null ) {
        synchronized ( this ) {
          w = worker;
          if ( w == null ) {
            w = workerProvider.get();
            setUp( w );
            worker = w;
          }
        }
      }
      return w;
    }
    return current();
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
    return current( options ).findFile( baseFile, uri, options );
  }

  @Override
  public FileObject createFileSystem( String scheme, FileObject file, FileSystemOptions options ) throws FileSystemException {
    return current( options ).createFileSystem( scheme, file, options );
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
    FileProvider w = worker;
    if ( w instanceof VfsComponent ) {
      ( (VfsComponent) w ).close();
    }
  }
}
