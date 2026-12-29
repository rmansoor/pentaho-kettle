// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

import java.util.ServiceLoader;

/** Finds the installed {@link LicenseCheck}. */
public final class LicenseChecks {

  private LicenseChecks() {
  }

  /**
   * The first {@link LicenseCheck} {@link ServiceLoader} finds with this class's class loader, else
   * {@link OpenLicenseCheck}.
   */
  public static LicenseCheck get() {
    return find( LicenseChecks.class.getClassLoader() );
  }

  static LicenseCheck find( ClassLoader loader ) {
    for ( LicenseCheck check : ServiceLoader.load( LicenseCheck.class, loader ) ) {
      return check;
    }
    return new OpenLicenseCheck();
  }

  /**
   * Runs {@code check}: returns its result when Kettle may start, else throws {@link LicenseRefusedException}.
   */
  public static LicenseResult require( LicenseCheck check ) {
    LicenseResult result = check.check();
    if ( result == null ) {
      throw new LicenseRefusedException( LicenseResult.refused( "The licence check gave no answer" ) );
    }
    if ( !result.allowsStart() ) {
      throw new LicenseRefusedException( result );
    }
    return result;
  }

  /** The {@link LicenseRefusedException} behind {@code e}, if that is why Kettle didn't start; else null. */
  public static LicenseRefusedException refusal( Throwable e ) {
    for ( Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause() ) {
      if ( t instanceof LicenseRefusedException refused ) {
        return refused;
      }
    }
    return null;
  }
}
