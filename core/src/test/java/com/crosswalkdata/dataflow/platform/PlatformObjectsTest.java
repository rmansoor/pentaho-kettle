// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

public class PlatformObjectsTest {

  /** Stands in for PentahoSystem: same static method shape. */
  public static final class FakeSystem {
    static final List<Object> REGISTERED = new ArrayList<>();

    public static Object registerObject( Object object ) {
      if ( "refuse".equals( object ) ) {
        throw new IllegalArgumentException( "no" );
      }
      REGISTERED.add( object );
      return null;
    }
  }

  /** A class without a registerObject method. */
  public static final class NoRegisterMethod {
  }

  @Before
  public void clear() {
    FakeSystem.REGISTERED.clear();
  }

  @Test
  public void withoutPlatformNothingHappens() {
    // pentaho-platform-core is not a dependency of kettle-core, so the real class is absent here
    assertFalse( PlatformObjects.register( new Object() ) );
  }

  @Test
  public void withPlatformTheObjectIsRegistered() {
    Object analyzer = new Object();
    assertTrue( PlatformObjects.register( analyzer, FakeSystem.class.getName() ) );
    assertEquals( 1, FakeSystem.REGISTERED.size() );
    assertSame( analyzer, FakeSystem.REGISTERED.get( 0 ) );
  }

  @Test
  public void nullIsIgnored() {
    assertFalse( PlatformObjects.register( null, FakeSystem.class.getName() ) );
    assertTrue( FakeSystem.REGISTERED.isEmpty() );
  }

  @Test
  public void classWithoutRegisterMethodCountsAsAbsent() {
    assertFalse( PlatformObjects.register( new Object(), NoRegisterMethod.class.getName() ) );
  }

  @Test
  public void platformRefusalIsReported() {
    try {
      PlatformObjects.register( "refuse", FakeSystem.class.getName() );
      fail( "expected IllegalStateException" );
    } catch ( IllegalStateException e ) {
      assertTrue( e.getCause() instanceof IllegalArgumentException );
    }
  }
}
