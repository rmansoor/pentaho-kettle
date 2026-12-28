/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import org.junit.Test;
import org.pentaho.di.connections.ConnectionDetails;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.metastore.persist.MetaStoreElementType;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * What a user's saved connections and runs depend on stays as it is (CWBA-1133: the plugin's package and artifacts were
 * renamed): the scheme, the name PDI keeps a connection under, and the ids PDI registers the plugin and its extension
 * points by. A saved connection names no Java class, so renaming one never breaks it.
 */
public class StoredIdentifiersTest {

  @Test
  public void theSchemeTheElementTypeAndThePluginIdsAreTheOnesSavedConnectionsAndRunsUse() throws Exception {
    assertEquals( "vfsc", CloudStorageDetails.TYPE );
    assertEquals( "Cloud storage (VFS) connection",
      CloudStorageDetails.class.getAnnotation( MetaStoreElementType.class ).name() );
    assertEquals( "HelixVfsConnections", HelixVfsLifecyclePlugin.ID );
    // the run grants' extension points exist on the PDI 11.1 line only
    Class<?> grants = classOrNull( "com.crosswalkdata.helix.vfs.grant.RunGrants" );
    if ( grants != null ) {
      assertEquals( "HelixVfsRunGrantTransFinish", extensionPointId( grants, "OnTransFinish" ) );
      assertEquals( "HelixVfsRunGrantJobFinish", extensionPointId( grants, "OnJobFinish" ) );
    }
  }

  @Test
  public void thePluginLivesInTheCrossWalkPackageAndNothingIsLeftInTheOldOne() {
    assertEquals( "com.crosswalkdata.helix.vfs", CloudStorageDetails.class.getPackageName() );
    assertThrows( ClassNotFoundException.class,
      () -> Class.forName( "org.pentaho.di.plugins.helixvfs.CloudStorageDetails" ) );
  }

  @Test
  public void aSavedConnectionNamesNoJavaClassAndLoadsAgain() throws Exception {
    ConnectionManager connections = Pipelines.start();
    CloudStorageDetails d = CloudStorageDetailsTest.s3( "stable-ids" );
    d.secretsMap( Map.of( "secretKey", "${STABLE_IDS_SECRET}" ) );    // a variable is saved as written: no AES needed
    assertTrue( connections.save( d ) );

    String xml = Pipelines.savedFile( "stable-ids" );             // under the element type's name, see Pipelines
    for ( String className : new String[] { "org.pentaho.di.plugins.helixvfs", "com.crosswalkdata", "CloudStorageDetails" } ) {
      assertFalse( "the saved connection must not name " + className, xml.contains( className ) );
    }
    assertTrue( xml.contains( "sales-bucket" ) );
    assertTrue( xml.contains( "${STABLE_IDS_SECRET}" ) );

    ConnectionDetails back = connections.getConnectionDetails( CloudStorageDetails.TYPE, "stable-ids" );
    assertNotNull( back );
    assertEquals( "sales-bucket", ( (CloudStorageDetails) back ).getContainer() );
  }

  private static Class<?> classOrNull( String name ) {
    try {
      return Class.forName( name );
    } catch ( ClassNotFoundException e ) {
      return null;
    }
  }

  private static String extensionPointId( Class<?> outer, String inner ) throws Exception {
    for ( Class<?> c : outer.getDeclaredClasses() ) {
      if ( c.getSimpleName().equals( inner ) ) {
        return c.getAnnotation( org.pentaho.di.core.extension.ExtensionPoint.class ).id();
      }
    }
    throw new AssertionError( "no " + inner + " in " + outer );
  }
}
