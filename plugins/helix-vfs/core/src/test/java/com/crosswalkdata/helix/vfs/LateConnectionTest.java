/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.azure.AzureProvider;
import io.github.rmansoor.vfs.commons.ResolvedConnection;
import io.github.rmansoor.vfs.s3.S3Provider;
import org.apache.commons.vfs2.FileSystemOptions;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;
import org.pentaho.di.metastore.MetaStoreConst;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * CWBA-1516: a PDI that runs for a long time (Carte, a Tray worker) finds a cloud storage connection saved after it
 * first read its connections, without a restart. PDI's connection manager reads the names once; the plugin reads the
 * connection store itself when the manager doesn't know a name.
 */
public class LateConnectionTest {

  private static final String SECRET = "late-connection-secret-0123456789";

  private static ConnectionManager connections;

  @BeforeClass
  public static void startPdi() throws Exception {
    connections = Pipelines.start();
    StorageTypes.use( new S3Provider(), new AzureProvider() );
  }

  private static CloudStorageDetails s3( String name ) {
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( "s3" );
    d.setContainer( "pdi-smoke" );
    d.setAuthMethod( "keys" );
    d.settingsMap( Map.of( "accessKey", "kettle", "endpoint", "http://minio:9000", "region", "us-east-1",
      "pathStyleAccess", "true" ) );
    d.secretsMap( Map.of( "secretKey", "${LATE_SECRET}" ) );
    return d;
  }

  private static FileSystemOptions runWithSecret() {
    Variables run = new Variables();
    run.initializeVariablesFrom( null );
    run.setVariable( "LATE_SECRET", SECRET );
    FileSystemOptions options = new FileSystemOptions();
    KettleGenericFileSystemConfigBuilder.getInstance().setParameter( options, "VariableSpace", run, "vfsc://late-minio/" );
    return options;
  }

  @Test
  public void thePluginsOwnResolverFindsAConnectionSavedAfterTheManagerReadItsNames() throws Exception {
    PdiConnectionResolver resolver = new PdiConnectionResolver(); // exactly as the plugin mounts it
    // the worker's first lookup, of another name: the manager reads its names now
    assertThrows( VfsException.NotFound.class, () -> resolver.resolve( "not-saved", runWithSecret() ) );
    // another PDI saves a connection to the same store; this manager is not told
    assertTrue( connections.save( MetaStoreConst.getDefaultMetastoreSupplier().get(), s3( "late-default" ), true ) );
    ResolvedConnection resolved = resolver.resolve( "late-default", runWithSecret() );
    assertEquals( SECRET, resolved.secrets().get( "secretKey" ) );
  }
}
