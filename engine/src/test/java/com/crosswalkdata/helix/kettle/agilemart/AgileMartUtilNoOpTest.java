/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.agilemart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import org.junit.Test;
import org.pentaho.di.core.ProvidesDatabaseConnectionInformation;
import org.pentaho.di.trans.steps.tableagilemart.AgileMartUtil;

/**
 * CWBA-1209: the server's stock MonetDB Bulk Loader plugin creates an AgileMartUtil in its constructor and calls
 * updateMetadata after each load and truncate, so the class keeps its name and API; it no longer records anything.
 */
public class AgileMartUtilNoOpTest {

  @Test
  public void keepsTheApiThePluginLinksTo() throws Exception {
    assertTrue( Modifier.isPublic( AgileMartUtil.class.getConstructor().getModifiers() ) );
    Method update = AgileMartUtil.class.getMethod( "updateMetadata", ProvidesDatabaseConnectionInformation.class, long.class );
    assertEquals( void.class, update.getReturnType() );
  }

  @Test
  public void updateMetadataTouchesNothing() {
    ProvidesDatabaseConnectionInformation step = mock( ProvidesDatabaseConnectionInformation.class );
    AgileMartUtil util = new AgileMartUtil();
    util.updateMetadata( step, 42 );
    util.updateMetadata( step, -1 );
    verifyNoInteractions( step );
  }

  @Test
  public void noMetadataRegistryOnTheClassPath() {
    try {
      Class.forName( "org.pentaho.metadata.registry.RegistryFactory" );
      throw new AssertionError( "pentaho-registry is still on kettle-engine's test class path" );
    } catch ( ClassNotFoundException expected ) {
      // CWBA-1209: kettle-engine no longer depends on it
    }
  }
}
