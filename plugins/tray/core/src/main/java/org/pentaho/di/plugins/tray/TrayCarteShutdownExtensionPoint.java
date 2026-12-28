/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * Deregisters this Carte from Tray when it stops. CarteShutdown runs first in WebServer.stopServer(), so SIGTERM, the
 * JVM shutdown hook and /kettle/stopCarte all deregister while logging and the network still work.
 */
@ExtensionPoint( id = "TrayCarteShutdown", extensionPointId = "CarteShutdown",
  description = "Deregisters this Carte from Tray, the worker registry" )
public class TrayCarteShutdownExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    TrayCarte.stop();
  }
}
