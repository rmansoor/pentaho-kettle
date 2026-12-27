/* Copyright (c) 2026 CrossWalk Data. All rights reserved. See LICENSE.txt. */

package com.crosswalkdata.helix.vfs.server;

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
