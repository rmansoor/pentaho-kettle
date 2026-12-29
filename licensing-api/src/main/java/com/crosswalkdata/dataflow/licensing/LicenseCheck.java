// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

/**
 * Decides whether this machine may start Kettle (Spoon, Pan, Kitchen, Carte), and what to tell the user.
 *
 * <p>Kettle's start-up asks {@link LicenseChecks#get()} once. An implementation is found with
 * {@link java.util.ServiceLoader}; without one, {@link OpenLicenseCheck} lets everything start.
 */
public interface LicenseCheck {

  /** Checks the licence of this machine. Never throws: a failure is a result that doesn't allow the start. */
  LicenseResult check();
}
