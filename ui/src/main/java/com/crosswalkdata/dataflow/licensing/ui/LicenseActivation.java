// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing.ui;

import com.crosswalkdata.dataflow.licensing.LicenseResult;
import java.util.ServiceLoader;
import org.eclipse.swt.widgets.Display;

/**
 * An activation window Spoon opens when the licence check asks for activation. A product build installs one with
 * META-INF/services/com.crosswalkdata.dataflow.licensing.ui.LicenseActivation; the public build has none.
 */
public interface LicenseActivation {

  /**
   * Lets the user activate this machine.
   *
   * @param display Spoon's display
   * @param license what the licence check found (its reason says what is wrong)
   * @return true when the machine is now activated and Kettle may start
   */
  boolean open( Display display, LicenseResult license );

  /**
   * Opens the installed activation window, if the check asks for activation and one is installed.
   *
   * @return true when the machine is now activated; false when no window is installed, the check refused outright,
   *         or the user gave up
   */
  static boolean activate( Display display, LicenseResult license ) {
    if ( license == null || license.status() != LicenseResult.Status.NEEDS_ACTIVATION ) {
      return false;
    }
    for ( LicenseActivation activation : ServiceLoader.load( LicenseActivation.class,
      LicenseActivation.class.getClassLoader() ) ) {
      return activation.open( display, license );
    }
    return false;
  }
}
