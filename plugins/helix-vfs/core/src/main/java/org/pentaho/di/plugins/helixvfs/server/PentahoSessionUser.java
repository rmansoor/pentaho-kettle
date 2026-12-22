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

import org.pentaho.platform.api.engine.IPentahoSession;
import org.pentaho.platform.engine.core.system.PentahoSessionHolder;

/** The user the server is acting for on this thread: the signed-in user, or a schedule's owner during its run. */
final class PentahoSessionUser {

  private PentahoSessionUser() {
  }

  /** The session's user name; null when this thread has no session or the session has no name. */
  static String current() {
    IPentahoSession session = PentahoSessionHolder.getSession();
    String name = session == null ? null : session.getName();
    return name == null || name.isBlank() ? null : name;
  }
}
