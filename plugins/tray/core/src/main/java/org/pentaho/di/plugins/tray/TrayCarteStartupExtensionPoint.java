/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.www.WebServer;

/** Registers this Carte with Tray once its web server is listening. */
@ExtensionPoint( id = "TrayCarteStartup", extensionPointId = "CarteStartup",
  description = "Registers this Carte with Tray, the worker registry" )
public class TrayCarteStartupExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    TrayCarte.start( log, object instanceof WebServer ? (WebServer) object : null );
  }
}
