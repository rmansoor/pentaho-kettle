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
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsPreset;
import io.github.rmansoor.vfs.VfsProvider;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A client that remembers the folders it made. On an object store a folder exists only while something is in it, so a
 * folder just made reads as missing. Kettle makes a folder, lets go of the file object (its files cache is weak) and
 * asks again before writing into it: Text file output's "create parent folder" then fails with "Parent directory ...
 * does not exist". This client answers for the folders it made, and those above them, until something at or above
 * them is deleted. A client belongs to one file system, so one user (or one run) and one connection.
 */
public final class MadeFolders implements VfsClient {

  private final VfsClient client;
  private final Set<VfsPath> made = ConcurrentHashMap.newKeySet();

  private MadeFolders( VfsClient client ) {
    this.client = client;
  }

  /** The client, remembering the folders it makes. */
  public static VfsClient remembering( VfsClient client ) {
    return client instanceof MadeFolders ? client : new MadeFolders( client );
  }

  /** The provider, its clients remembering the folders they make. */
  public static VfsProvider remembering( VfsProvider provider ) {
    return new VfsProvider() {
      @Override
      public String type() {
        return provider.type();
      }

      @Override
      public String label() {
        return provider.label();
      }

      @Override
      public List<VfsField> fields() {
        return provider.fields();
      }

      @Override
      public List<String> authMethods() {
        return provider.authMethods();
      }

      @Override
      public Set<Capability> capabilities() {
        return provider.capabilities();
      }

      @Override
      public List<VfsPreset> presets() {
        return provider.presets();
      }

      @Override
      public OptionalLong maxObjectSize() {
        return provider.maxObjectSize();
      }

      @Override
      public VfsClient open( VfsConnection connection, Map<String, String> secrets ) throws VfsException {
        return remembering( provider.open( connection, secrets ) );
      }

      @Override
      public List<String> problems( VfsConnection connection, Map<String, String> secrets ) {
        return provider.problems( connection, secrets );
      }
    };
  }

  @Override
  public Page list( VfsPath folder, String glob, int limit, String pageToken ) throws VfsException {
    return client.list( folder, glob, limit, pageToken );
  }

  @Override
  public VfsEntry stat( VfsPath path ) throws VfsException {
    try {
      return client.stat( path );
    } catch ( VfsException.NotFound e ) {
      if ( made.contains( path ) ) {
        return VfsEntry.folder( path );
      }
      throw e;
    }
  }

  @Override
  public boolean exists( VfsPath path ) throws VfsException {
    return client.exists( path ) || made.contains( path );
  }

  @Override
  public InputStream read( VfsPath file ) throws VfsException {
    return client.read( file );
  }

  @Override
  public VfsEntry write( VfsPath file, InputStream in, long length, String contentType, boolean overwrite )
    throws VfsException {
    return client.write( file, in, length, contentType, overwrite );
  }

  @Override
  public void mkdir( VfsPath folder ) throws VfsException {
    client.mkdir( folder );
    for ( Optional<VfsPath> p = Optional.of( folder ); p.isPresent() && !p.get().isRoot(); p = p.get().parent() ) {
      made.add( p.get() );
    }
  }

  @Override
  public void delete( VfsPath path ) throws VfsException {
    client.delete( path );
    made.removeIf( f -> f.startsWith( path ) );
  }

  @Override
  public void copy( VfsPath from, VfsPath to, boolean overwrite ) throws VfsException {
    client.copy( from, to, overwrite );
  }

  @Override
  public void probe() throws VfsException {
    client.probe();
  }

  @Override
  public void close() {
    client.close();
  }
}
