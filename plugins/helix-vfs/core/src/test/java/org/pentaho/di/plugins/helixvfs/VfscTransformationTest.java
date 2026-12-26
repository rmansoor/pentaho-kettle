/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/

package org.pentaho.di.plugins.helixvfs;

import io.github.rmansoor.vfs.local.LocalProvider;
import io.github.rmansoor.vfs.s3.S3Provider;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.core.vfs.KettleVFS;
import org.pentaho.di.trans.TransMeta;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A transformation reads and writes {@code vfsc://} files with unchanged PDI steps, through the plugin's connection
 * store and the library (a local folder provider here; the cloud stores in {@link EmulatorTransformationTest}).
 */
public class VfscTransformationTest {

  private static final String SECRET = "wJalrXUtnFEMI-not-a-real-secret-K7MDENG";

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static ConnectionManager connections;

  @BeforeClass
  public static void startPdi() throws Exception {
    connections = Pipelines.start();
  }

  @After
  public void backToPdisOwnEncoder() throws Exception {
    Pipelines.aesOff();
  }

  private Path localConnection( String name ) throws Exception {
    Path root = tmp.newFolder( name ).toPath().toRealPath();
    StorageTypes.use( new LocalProvider( List.of( root ) ), new S3Provider() );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( LocalProvider.TYPE );
    d.setContainer( root.toString() );
    connections.save( d );
    return root;
  }

  @Test
  public void aTransformationReadsAndWritesVfscFiles() throws Exception {
    Path root = localConnection( "local-sales" );
    Files.createDirectories( root.resolve( "in" ) );
    Files.writeString( root.resolve( "in/orders.csv" ), "name,amount\nalpha,1\nbeta,22\ngamma,333\n" );

    Pipelines.Run trans = Pipelines.run( Pipelines.copyCsv( "vfsc://local-sales/in/orders.csv", "vfsc://local-sales/out/orders-copy.csv" ) );

    assertFalse( trans.log, trans.failed );
    assertEquals( "name,amount\nalpha,1\nbeta,22\ngamma,333\n",
      Files.readString( root.resolve( "out/orders-copy.csv" ), StandardCharsets.UTF_8 ).replace( "\r\n", "\n" ) );
    // and the same file through PDI's own file API
    assertTrue( KettleVFS.getInstance().getFileObject( "vfsc://local-sales/out/orders-copy.csv" ).exists() );
  }

  @Test
  public void anUnknownConnectionFailsTheStepWithAPlainMessage() throws Exception {
    localConnection( "known" );
    Pipelines.Run trans = Pipelines.run( Pipelines.copyCsv( "vfsc://no-such-connection/in.csv", "vfsc://known/out.csv" ) );
    assertTrue( trans.log, trans.failed );
    assertTrue( trans.log, trans.log.contains( "There is no cloud storage connection with this name." ) );
  }

  @Test
  public void pvfsIsNotTakenOver() throws Exception {
    localConnection( "only-vfsc" );
    assertTrue( connections.getConnectionDetails( CloudStorageDetails.TYPE, "only-vfsc" ) instanceof CloudStorageDetails );
    // PDI's pvfs:// lists only its own VFS connection types: a cloud storage connection is not one of them
    boolean found;
    try {
      found = KettleVFS.getInstance().getFileObject( "pvfs://only-vfsc/" ).exists();
    } catch ( Exception refused ) {
      found = false;
    }
    assertFalse( found );
  }

  @Test
  public void secretsAreInNeitherTheSavedTransformationNorTheLog() throws Exception {
    // an S3 connection whose store can't be reached: the run fails, and says why, without the secret. The secret is
    // typed in, so it is saved with PDI's AES password encoder on.
    Pipelines.aesOn();
    StorageTypes.use( new S3Provider() );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( "unreachable" );
    d.setStorageType( "s3" );
    d.setContainer( "a-bucket" );
    d.setAuthMethod( "keys" );
    d.settingsMap( Map.of( "accessKey", "AKIANOTREAL", "endpoint", "http://127.0.0.1:9", "region", "us-east-1",
      "pathStyleAccess", "true" ) );
    d.secretsMap( Map.of( "secretKey", SECRET ) );
    connections.save( d );

    TransMeta meta = Pipelines.copyCsv( "vfsc://unreachable/in.csv", "vfsc://unreachable/out.csv" );
    String ktr = meta.getXML();
    assertFalse( ktr.contains( SECRET ) );
    assertTrue( ktr.contains( "vfsc://unreachable/in.csv" ) );

    Pipelines.Run trans = Pipelines.run( meta );
    assertTrue( trans.log, trans.failed );
    String log = trans.log;
    assertFalse( log, log.contains( SECRET ) );

    // a password in the address is refused before anything is reached, and not repeated
    Pipelines.Run withPassword = Pipelines.run( Pipelines.copyCsv( "vfsc://user:" + SECRET + "@unreachable/in.csv", "vfsc://unreachable/o.csv" ) );
    assertTrue( withPassword.log, withPassword.failed );
    assertFalse( withPassword.log.contains( SECRET ) );
  }
}
