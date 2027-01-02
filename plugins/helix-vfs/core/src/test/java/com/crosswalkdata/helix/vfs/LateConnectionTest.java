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
  public void aConnectionSavedAfterTheFirstLookupIsFoundWithoutARestartAndItsSecretIsInNoLog() throws Exception {
    // PDI's own manager and store, as the plugin mounts it; a clock of the test's for the short negative cache
    java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
    PdiConnectionResolver resolver =
      new PdiConnectionResolver( ConnectionManager::getInstance, MetaStoreConst::getDefaultMetastore, now::get );

    PrintStream out = System.out;
    PrintStream err = System.err;
    ByteArrayOutputStream log = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream( log, true, StandardCharsets.UTF_8 );
    System.setOut( capture );
    System.setErr( capture );
    try {
      // the worker's first lookup: the manager reads its names now, and "late-minio" isn't saved yet
      assertThrows( VfsException.NotFound.class, () -> resolver.resolve( "late-minio", runWithSecret() ) );

      // another PDI (the designer, SaveVfscConnection) saves it to the same store; this manager is not told
      assertTrue( connections.save( MetaStoreConst.getDefaultMetastoreSupplier().get(), s3( "late-minio" ), true ) );
      assertNull( "the manager still doesn't know it: the case this fixes",
        connections.getConnectionDetails( CloudStorageDetails.TYPE, "late-minio" ) );

      // found once the short negative cache of the first lookup has run out
      now.addAndGet( PdiConnectionResolver.UNKNOWN_FOR_MS + 1 );
      ResolvedConnection resolved = resolver.resolve( "late-minio", runWithSecret() );
      assertEquals( "pdi-smoke", resolved.connection().container() );
      assertEquals( SECRET, resolved.secrets().get( "secretKey" ) );
      assertFalse( "a resolved connection, logged by mistake, shows no secret", resolved.toString().contains( SECRET ) );

      // a wrong name still says what it said before
      VfsException wrong = assertThrows( VfsException.NotFound.class, () -> resolver.resolve( "no-such", runWithSecret() ) );
      assertEquals( "There is no cloud storage connection with this name.", wrong.getMessage() );

      // a connection whose secret variable isn't set where it is used: the message names the field, never a value
      VfsException unset = assertThrows( VfsException.InvalidPath.class,
        () -> resolver.resolve( "late-minio", new FileSystemOptions() ) );
      assertTrue( unset.getMessage(), unset.getMessage().contains( "'secretKey'" ) );
    } finally {
      System.setOut( out );
      System.setErr( err );
    }
    // everything PDI printed meanwhile (its log channels write to the console). The plugin's own slf4j lines are not in
    // it in this build: its test class path pairs slf4j-api 1.7 with slf4j-simple 2, which logs nothing.
    String logged = log.toString( StandardCharsets.UTF_8 );
    assertFalse( "the secret is in the log:\n" + logged, logged.contains( SECRET ) );
    assertFalse( Pipelines.savedFile( "late-minio" ).contains( SECRET ) );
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
