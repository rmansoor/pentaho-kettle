// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.steps;

import java.util.Map;

/**
 * Step types that this build no longer ships. A transformation that uses one still loads (the step shows as
 * missing), and the run says why the step is not available.
 */
public final class RemovedSteps {

  /** Step type id to the name users know the step by. */
  private static final Map<String, String> REMOVED = Map.of(
    // CWDI-624: needs ldapjdk, whose licence could not be confirmed for the shipped build
    "LDIFInput", "LDIF Input",
    // CWDI-624: needs SassyReader, whose licence could not be confirmed
    "SASInput", "SAS Input" );

  private RemovedSteps() {
  }

  /** The step's display name if this build removed the step type, otherwise {@code null}. */
  public static String removedStepName( String stepTypeId ) {
    return stepTypeId == null ? null : REMOVED.get( stepTypeId );
  }
}
