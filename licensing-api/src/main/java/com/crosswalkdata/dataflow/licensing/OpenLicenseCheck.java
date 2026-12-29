// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

/** The check used when no implementation is installed: everything may start. */
public final class OpenLicenseCheck implements LicenseCheck {

  @Override
  public LicenseResult check() {
    return LicenseResult.allowed();
  }
}
