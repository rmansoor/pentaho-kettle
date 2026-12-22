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

import org.pentaho.platform.api.vfs.IVfsConnectionService;

/** Lets tests in other packages act as a started server with a given service, or as a desktop. */
public final class ServerModeForTests {

  private ServerModeForTests() {
  }

  public static void started( IVfsConnectionService service ) {
    ServerMode.forTests( () -> true, () -> service );
  }

  public static void desktop() {
    ServerMode.forTests( () -> false, () -> null );
  }
}
