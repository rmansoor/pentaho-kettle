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

import io.github.rmansoor.vfs.commons.VfsFileSystemException;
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

import java.util.Collection;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Puts the acting user (from the server's session on this thread, never from the URI or a variable) into every lookup's
 * options. A lookup on a thread without a signed-in user is refused.
 */
final class ActingUserFileProvider implements FileProvider, VfsComponent {

  static final String NO_USER = "Cloud storage connections on this server need a signed-in user, or a schedule's owner;"
    + " this run has none.";

  private final FileProvider delegate;
  private final Supplier<String> user;

  ActingUserFileProvider( FileProvider delegate, Supplier<String> user ) {
    this.delegate = Objects.requireNonNull( delegate );
    this.user = Objects.requireNonNull( user );
  }

  private FileSystemOptions withUser( FileSystemOptions options ) throws FileSystemException {
    String u = user.get();
    if ( u == null ) {
      throw new VfsFileSystemException( VfsFileSystemException.Kind.ACCESS_DENIED, NO_USER );
    }
    return ActingUser.INSTANCE.with( options, u );
  }

  @Override
  public FileObject findFile( FileObject baseFile, String uri, FileSystemOptions options ) throws FileSystemException {
    return delegate.findFile( baseFile, uri, withUser( options ) );
  }

  @Override
  public FileObject createFileSystem( String scheme, FileObject file, FileSystemOptions options ) throws FileSystemException {
    return delegate.createFileSystem( scheme, file, withUser( options ) );
  }

  @Override
  public FileSystemConfigBuilder getConfigBuilder() {
    return delegate.getConfigBuilder();
  }

  @Override
  public Collection<Capability> getCapabilities() {
    return delegate.getCapabilities();
  }

  @Override
  public FileName parseUri( FileName root, String uri ) throws FileSystemException {
    return delegate.parseUri( root, uri );
  }

  @Override
  public void setLogger( Log logger ) {
    if ( delegate instanceof VfsComponent ) {
      ( (VfsComponent) delegate ).setLogger( logger );
    }
  }

  @Override
  public void setContext( VfsComponentContext context ) {
    if ( delegate instanceof VfsComponent ) {
      ( (VfsComponent) delegate ).setContext( context );
    }
  }

  @Override
  public void init() throws FileSystemException {
    if ( delegate instanceof VfsComponent ) {
      ( (VfsComponent) delegate ).init();
    }
  }

  @Override
  public void close() {
    if ( delegate instanceof VfsComponent ) {
      ( (VfsComponent) delegate ).close();
    }
  }
}
