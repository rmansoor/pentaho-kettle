// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.licensing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import org.junit.Test;

public class LicenseChecksTest {

  /** Installed through src/test/resources/META-INF/services (seen only by the test's own loader). */
  public static class Refusing implements LicenseCheck {
    @Override
    public LicenseResult check() {
      return LicenseResult.refused( "no licence here" );
    }
  }

  @Test
  public void withoutAnImplementationEverythingMayStart() {
    ClassLoader empty = new URLClassLoader( new URL[ 0 ], null );
    LicenseCheck check = LicenseChecks.find( empty );
    assertTrue( check instanceof OpenLicenseCheck );
    LicenseResult result = LicenseChecks.require( check );
    assertTrue( result.allowsStart() );
    assertTrue( result.notices().isEmpty() );
    assertNull( result.reason() );
  }

  @Test
  public void anInstalledImplementationIsUsed() {
    LicenseCheck check = LicenseChecks.find( getClass().getClassLoader() );
    assertTrue( check instanceof Refusing );
  }

  @Test
  public void aRefusalStopsTheStartWithItsReason() {
    try {
      LicenseChecks.require( new Refusing() );
      fail( "expected a refusal" );
    } catch ( LicenseRefusedException e ) {
      assertEquals( "no licence here", e.getMessage() );
      assertEquals( LicenseResult.Status.REFUSED, e.result().status() );
      RuntimeException wrapped = new RuntimeException( "start-up failed", new IllegalStateException( e ) );
      assertSame( e, LicenseChecks.refusal( wrapped ) );
    }
  }

  @Test
  public void noAnswerIsARefusal() {
    try {
      LicenseChecks.require( () -> null );
      fail( "expected a refusal" );
    } catch ( LicenseRefusedException e ) {
      assertEquals( LicenseResult.Status.REFUSED, e.result().status() );
    }
  }

  @Test
  public void needsActivationDoesNotAllowTheStart() {
    LicenseResult r = LicenseResult.needsActivation( "not activated" );
    assertEquals( LicenseResult.Status.NEEDS_ACTIVATION, r.status() );
    assertTrue( !r.allowsStart() );
  }

  @Test
  public void noticesAreKept() {
    LicenseResult r = LicenseResult.allowed( List.of( new LicenseResult.Notice( LicenseResult.Notice.Level.WARNING,
      "expires soon" ) ) );
    assertTrue( r.allowsStart() );
    assertEquals( "expires soon", r.notices().get( 0 ).text() );
    assertNull( LicenseChecks.refusal( new RuntimeException( "other" ) ) );
  }
}
