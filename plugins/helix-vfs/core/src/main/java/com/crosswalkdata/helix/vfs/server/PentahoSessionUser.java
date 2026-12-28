/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs.server;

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
