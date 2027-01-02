/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.smb.SmbProvider;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.trans.TransMeta;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * CWBA-1046 in PDI: a transformation reads a CSV from, and writes one to, a Samba share through a connection of type
 * SMB, as a user of Spoon saves it. The server is the image the storage library's SMB tests use, pinned by digest, with
 * the share set up as the library's README asks ({@code follow symlinks = no}, {@code wide links = no}). Skipped
 * without Docker, unless {@code helixvfs.emulators.required=true} (as in CI), which fails it instead.
 * <p>
 * The account's password is made up for each run; it is a test value only.
 */
public class SmbTransformationTest {

  static final String IMAGE = "ghcr.io/servercontainers/samba@sha256:8de9da6e58266c851fdd8bf8fa970203805d473d61ff8cbff4abd01e6683222e";
  private static final String USER = "pdi";
  private static final String SHARE = "data";
  private static final String PASSWORD = UUID.randomUUID().toString();
  private static final String CSV = "name,amount\nalpha,1\nbeta,22\ngamma,333\n";
  private static final String RUN = "run-" + System.nanoTime();

  private static GenericContainer<?> samba;
  private static ConnectionManager connections;

  @BeforeClass
  public static void start() throws Exception {
    boolean docker;
    try {
      docker = DockerClientFactory.instance().isDockerAvailable();
    } catch ( RuntimeException e ) {
      docker = false;
    }
    if ( Boolean.getBoolean( "helixvfs.emulators.required" ) && !docker ) {
      throw new IllegalStateException( "Docker is required (helixvfs.emulators.required=true) and is not available." );
    }
    assumeTrue( "Docker is not available: the Samba runs are skipped.", docker );
    connections = Pipelines.start();
    StorageTypes.use( new SmbProvider() );

    samba = new GenericContainer<>( DockerImageName.parse( IMAGE ) )
      .withEnv( "ACCOUNT_" + USER, PASSWORD )
      .withEnv( "UID_" + USER, "1000" )
      .withEnv( "AVAHI_DISABLE", "1" )
      .withEnv( "WSDD2_DISABLE", "1" )
      .withEnv( "NETBIOS_DISABLE", "1" )
      .withEnv( "DISABLE_FRUIT_DEFAULTS", "1" )
      .withEnv( "SAMBA_VOLUME_CONFIG_" + SHARE, "[" + SHARE + "]; path = /shares/" + SHARE + "; valid users = " + USER
        + "; guest ok = no; read only = no; browseable = yes; follow symlinks = no; wide links = no" )
      .withCreateContainerCmdModifier( cmd -> cmd.getHostConfig()
        .withTmpFs( Map.of( "/shares/" + SHARE, "rw,uid=1000,gid=1000,mode=0777" ) ) )
      .withExposedPorts( 445 )
      .waitingFor( Wait.forLogMessage( ".*smbd version .* started.*", 1 ).withStartupTimeout( Duration.ofMinutes( 3 ) ) );
    samba.start();

    save( "samba", PASSWORD );
    awaitReady();
  }

  @AfterClass
  public static void stop() {
    if ( samba != null ) {
      samba.stop();
    }
  }

  /** Saves the connection with the password as a variable, set on the runs only (as the Load Secrets job entry does). */
  private static void save( String name, String password ) {
    String variable = "HELIXVFS_E2E_" + name.toUpperCase().replace( '-', '_' ) + "_PASSWORD";
    Pipelines.RUN_VARIABLES.put( variable, password );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( "smb" );
    d.setContainer( "//" + samba.getHost() + "/" + SHARE );
    d.setAuthMethod( SmbProvider.AUTH_PASSWORD );
    Map<String, String> settings = new LinkedHashMap<>();
    settings.put( "port", Integer.toString( samba.getMappedPort( 445 ) ) );
    settings.put( "username", USER );
    d.settingsMap( settings );
    d.secretsMap( Map.of( "password", "${" + variable + "}" ) );
    assertEquals( List.of(), CloudStorageConnectionProvider.problems( d ) );
    connections.save( d );
  }

  private static VfsClient open( String connection ) throws Exception {
    CloudStorageDetails d = (CloudStorageDetails) connections.getConnectionDetails( CloudStorageDetails.TYPE, connection );
    return StorageTypes.of( d.getStorageType() ).orElseThrow().open( d.toVfsConnection(),
      SecretStorage.resolve( d.secretsMap(), Pipelines.runVariables() ) );
  }

  /** smbd logs "started" before it takes connections, and Docker's port proxy resets them meanwhile: sign in until it answers. */
  private static void awaitReady() throws Exception {
    long end = System.nanoTime() + Duration.ofSeconds( 90 ).toNanos();
    while ( true ) {
      try ( VfsClient c = open( "samba" ) ) {
        c.probe();
        return;
      } catch ( Exception e ) {
        if ( System.nanoTime() > end ) {
          throw e;
        }
        Thread.sleep( 500 );
      }
    }
  }

  private static void put( String path, String content ) throws Exception {
    try ( VfsClient c = open( "samba" ) ) {
      byte[] b = content.getBytes( StandardCharsets.UTF_8 );
      c.write( VfsPath.of( path ), new ByteArrayInputStream( b ), b.length, "text/csv", true );
    }
  }

  private static String get( String path ) throws Exception {
    try ( VfsClient c = open( "samba" ); InputStream in = c.read( VfsPath.of( path ) ) ) {
      return new String( in.readAllBytes(), StandardCharsets.UTF_8 ).replace( "\r\n", "\n" );
    }
  }

  @Test
  public void aTransformationReadsFromAndWritesToAShare() throws Exception {
    put( "in/orders.csv", CSV );
    Pipelines.Run trans = Pipelines.run( Pipelines.copyCsv( "vfsc://samba/in/orders.csv", "vfsc://samba/out/" + RUN + "/orders-copy.csv" ) );
    assertFalse( trans.log, trans.failed );
    assertEquals( CSV, get( "out/" + RUN + "/orders-copy.csv" ) );
    assertFalse( "the password is not in the log", trans.log.contains( PASSWORD ) );
  }

  @Test
  public void aWrongPasswordFailsWithoutShowingIt() throws Exception {
    String wrong = "definitely-not-the-password-42";
    save( "samba-wrong", wrong );
    put( "wrong/orders.csv", CSV );
    TransMeta meta = Pipelines.copyCsv( "vfsc://samba-wrong/wrong/orders.csv", "vfsc://samba/wrong/out.csv" );
    Pipelines.Run trans = Pipelines.run( meta );
    assertTrue( trans.log, trans.failed );
    assertFalse( trans.log.contains( wrong ) );
    assertFalse( trans.log.contains( PASSWORD ) );
    assertFalse( meta.getXML().contains( wrong ) );
  }
}
