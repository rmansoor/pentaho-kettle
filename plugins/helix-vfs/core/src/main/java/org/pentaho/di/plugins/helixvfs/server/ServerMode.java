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

import io.github.rmansoor.vfs.commons.VfsConnectionFileProvider;
import org.apache.commons.vfs2.provider.FileProvider;
import org.apache.commons.vfs2.provider.VfsComponentContext;
import org.pentaho.platform.api.vfs.IVfsConnectionService;
import org.pentaho.platform.engine.core.system.PentahoSystem;

import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Whether PDI runs inside a Helix server, and {@code vfsc://} for that case. Only this package touches the platform's
 * classes, and only once {@link #active()} said yes, so a desktop PDI never needs them.
 */
public final class ServerMode {

  private static volatile BooleanSupplier started = ServerMode::platformStarted;
  private static volatile Supplier<IVfsConnectionService> service = () -> PentahoSystem.get( IVfsConnectionService.class );

  private ServerMode() {
  }

  /** True inside a Helix (Pentaho) server that has finished starting. False on a desktop, in Pan, Kitchen or Carte. */
  public static boolean active() {
    return started.getAsBoolean();
  }

  private static boolean platformStarted() {
    try {
      return PentahoSystem.getInitializedOK();
    } catch ( LinkageError e ) {
      // no platform, or not all of it, in this PDI
      return false;
    }
  }

  /** Tests: a server that has started or not, and its service, without a platform. */
  static void forTests( BooleanSupplier isStarted, Supplier<IVfsConnectionService> theService ) {
    started = isStarted;
    service = theService;
  }

  /** {@code vfsc://} through the server's VFS connections service, as the acting user. */
  public static FileProvider provider( VfsComponentContext context ) {
    Supplier<IVfsConnectionService> current = () -> service.get();
    return new ActingUserFileProvider(
      new VfsConnectionFileProvider( new ServerConnectionResolver( current ), type -> ServerStorage.TYPE.equals( type )
        ? Optional.of( new ServerStorage( current ) ) : Optional.empty() ),
      PentahoSessionUser::current );
  }
}
