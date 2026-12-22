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

import org.apache.commons.vfs2.FileSystem;
import org.apache.commons.vfs2.FileSystemConfigBuilder;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.AbstractFileSystem;

/**
 * The acting user in a lookup's options. Options are part of commons-vfs2's key for its file systems, so each user
 * gets a file system, a connection lookup and a storage client of their own; nothing one user's file system has
 * learned is shown to another.
 */
final class ActingUser extends FileSystemConfigBuilder {

  static final ActingUser INSTANCE = new ActingUser();
  private static final String USER = "actingUser";

  private ActingUser() {
    super( "helixvfs." );
  }

  /** A copy of {@code options} (none: new ones) with {@code user} as the acting user. */
  FileSystemOptions with( FileSystemOptions options, String user ) {
    FileSystemOptions copy = options == null ? new FileSystemOptions() : (FileSystemOptions) options.clone();
    setParam( copy, USER, user );
    return copy;
  }

  /** The acting user in {@code options}; null when there is none. */
  String of( FileSystemOptions options ) {
    return options == null ? null : getString( options, USER, null );
  }

  @Override
  protected Class<? extends FileSystem> getConfigClass() {
    return AbstractFileSystem.class;
  }
}
