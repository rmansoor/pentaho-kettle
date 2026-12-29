// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

/** Kettle's start-up refused: the licence check didn't allow it. Its message is the check's reason. */
public class LicenseRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final transient LicenseResult result;

  public LicenseRefusedException( LicenseResult result ) {
    super( result.reason() );
    this.result = result;
  }

  public LicenseResult result() {
    return result;
  }
}
