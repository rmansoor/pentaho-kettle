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

import io.github.rmansoor.vfs.commons.VfsConnectionResolver;
import io.github.rmansoor.vfs.commons.VfsUris;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemManager;
import org.apache.commons.vfs2.impl.DefaultFileSystemManager;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.core.annotations.KettleLifecyclePlugin;
import org.pentaho.di.core.lifecycle.KettleLifecycleListener;
import org.pentaho.di.core.lifecycle.LifecycleException;
import org.pentaho.di.core.vfs.KettleVFS;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts the plugin (CWBA-395): loads the storage providers, adds the "Cloud storage (VFS)" connection type to PDI's
 * connection manager, and mounts {@code vfsc://<connection>/<path>} in PDI's file system manager, so that every file
 * step reads and writes cloud storage with no change to the steps.
 */
@KettleLifecyclePlugin( id = HelixVfsLifecyclePlugin.ID, name = "Cloud storage (VFS) connections" )
public class HelixVfsLifecyclePlugin implements KettleLifecycleListener {

  public static final String ID = "HelixVfsConnections";

  private static final Logger LOG = LoggerFactory.getLogger( HelixVfsLifecyclePlugin.class );

  @Override
  public void onEnvironmentInit() throws LifecycleException {
    StorageTypes.load( HelixVfsLifecyclePlugin.class.getClassLoader() );
    VfsConnectionResolver resolver = new PdiConnectionResolver();
    ConnectionManager manager = ConnectionManager.getInstance();
    if ( manager != null ) {
      manager.addConnectionProvider( CloudStorageDetails.TYPE, new CloudStorageConnectionProvider() );
    }
    mount( KettleVFS.getInstance().getFileSystemManager(), resolver );
  }

  /** Adds {@code vfsc://} to the manager, once. */
  static void mount( FileSystemManager fsm, VfsConnectionResolver resolver ) throws LifecycleException {
    if ( !( fsm instanceof DefaultFileSystemManager ) ) {
      LOG.error( "Cloud storage (VFS): unexpected file system manager {}; vfsc:// is not available", fsm.getClass().getName() );
      return;
    }
    DefaultFileSystemManager dfsm = (DefaultFileSystemManager) fsm;
    if ( dfsm.hasProvider( VfsUris.SCHEME ) ) {
      return;
    }
    try {
      // the metastore's connections on a desktop, the server's as the acting user inside a Helix server
      dfsm.addProvider( VfsUris.SCHEME, new VfscFileProvider( resolver ) );
      LOG.info( "Cloud storage (VFS): vfsc:// mounted ({})", StorageTypes.OFFERED );
    } catch ( FileSystemException e ) {
      throw new LifecycleException( "Cloud storage (VFS): vfsc:// could not be mounted: " + e.getMessage(), e, false );
    }
  }

  @Override
  public void onEnvironmentShutdown() {
    // the file system manager closes the clients when PDI closes it
  }
}
