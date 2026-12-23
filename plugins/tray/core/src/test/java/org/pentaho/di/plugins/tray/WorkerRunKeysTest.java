/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 *******************************************************************************
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentMatchers;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

public class WorkerRunKeysTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();
  private Path file;

  @BeforeClass
  public static void initEncr() throws KettleException {
    org.pentaho.di.core.logging.KettleLogStore.init();
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void setUp() {
    file = tmp.getRoot().toPath().resolve( ".kettle" ).resolve( WorkerRunKeys.FILE_NAME );
  }

  @Test
  public void theKeysAreMadeOnceAndOnlyTheOwnerCanReadThem() throws Exception {
    WorkerRunKeys first = WorkerRunKeys.loadOrCreate( file );
    assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( file ) ) );
    Files.setPosixFilePermissions( file, PosixFilePermissions.fromString( "rw-r--r--" ) );
    WorkerRunKeys again = WorkerRunKeys.loadOrCreate( file );
    assertEquals( first.publicKeys(), again.publicKeys() );
    assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( file ) ) );
    try ( var files = Files.list( file.getParent() ) ) {
      assertEquals( "no copy is left behind", 1, files.count() );
    }
  }

  @Test
  public void onlyPublicHalvesAreOfferedAndShown() throws Exception {
    WorkerRunKeys keys = WorkerRunKeys.loadOrCreate( file );
    List<Map<String, Object>> offered = keys.publicKeys();
    assertEquals( "enc", offered.get( 0 ).get( "use" ) );
    assertEquals( "sig", offered.get( 1 ).get( "use" ) );
    assertNotEquals( offered.get( 0 ).get( "kid" ), offered.get( 1 ).get( "kid" ) );
    for ( Map<String, Object> key : offered ) {
      assertEquals( java.util.Set.of( "kty", "crv", "x", "y", "use", "kid" ), key.keySet() );
      assertEquals( 43, ( (String) key.get( "x" ) ).length() );
      assertEquals( 43, ( (String) key.get( "y" ) ).length() );
    }
    assertEquals( "WorkerRunKeys[" + keys.fingerprint() + "]", keys.toString() );
  }

  /** The key ids of the contract's example worker, and the fingerprint Tray shows for it. */
  @Test
  public void idsAndFingerprintFollowTheContract() throws Exception {
    assertEquals( "9hbGAq_-MRGdMTXkBkf6WqPWZ-dRkkqnwlQIwrVQdgQ", WorkerRunKeys.thumbprint(
      "0LWv-7GXU7mw8vfzKaIcoEtBMrS-tKup6BOC_uQe19o", "i50rHuzIz9ys71MS6mSHgCAOlRLyehd4hcjPZggBoJg" ) );
    assertTrue( WorkerRunKeys.loadOrCreate( file ).fingerprint().matches( "([0-9a-f]{4} ){7}[0-9a-f]{4}" ) );
    assertEquals( "4fa7 6a23 87e5 d851 f02d 5fa0 1b0e c46d", WorkerRunKeys.fingerprint(
      "9hbGAq_-MRGdMTXkBkf6WqPWZ-dRkkqnwlQIwrVQdgQ", "l35ju2XHDDvB2qfXb_90VTF4Xve07Uca0s_yTsocNqo" ) );
  }

  @Test
  public void signsAsJwsWantsIt() throws Exception {
    WorkerRunKeys keys = WorkerRunKeys.loadOrCreate( file );
    byte[] text = "header.claims".getBytes( StandardCharsets.UTF_8 );
    byte[] signature = keys.sign( text );
    assertEquals( 64, signature.length );
    Map<String, Object> jwk = keys.publicKeys().get( 1 );
    AlgorithmParameters p = AlgorithmParameters.getInstance( "EC" );
    p.init( new ECGenParameterSpec( "secp256r1" ) );
    PublicKey key = KeyFactory.getInstance( "EC" ).generatePublic( new ECPublicKeySpec(
      new ECPoint( number( jwk.get( "x" ) ), number( jwk.get( "y" ) ) ), p.getParameterSpec( ECParameterSpec.class ) ) );
    Signature s = Signature.getInstance( "SHA256withECDSAinP1363Format" );
    s.initVerify( key );
    s.update( text );
    assertTrue( s.verify( signature ) );
  }

  private static java.math.BigInteger number( Object text ) {
    return new java.math.BigInteger( 1, Base64.getUrlDecoder().decode( (String) text ) );
  }

  /** New keys need a new approval, so a damaged file isn't replaced in silence, and its content isn't quoted. */
  @Test
  public void aDamagedFileIsAnErrorAndStaysAsItIs() throws Exception {
    WorkerRunKeys.loadOrCreate( file );
    WorkerRunKeys.loadOrCreate( file.resolveSibling( "other" ) );
    com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
    var mine = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree( Files.readAllBytes( file ) );
    var other = json.readTree( Files.readAllBytes( file.resolveSibling( "other" ) ) );
    String d = mine.at( "/enc/d" ).asText();
    ( (com.fasterxml.jackson.databind.node.ObjectNode) mine.get( "enc" ) ).set( "d", other.at( "/enc/d" ) );
    for ( String content : new String[] { "", "{}", "{\"enc\":{\"x\":\"" + d, json.writeValueAsString( mine ) } ) {
      Files.writeString( file, content );
      try {
        WorkerRunKeys.loadOrCreate( file );
        fail( "accepted a damaged file" );
      } catch ( IOException e ) {
        assertEquals( "the file doesn't hold two P-256 key pairs", e.getMessage() );
        assertNull( e.getCause() );
      }
      assertEquals( content, Files.readString( file ) );
    }
  }

  private static TrayConfig config( String only ) throws KettleException {
    TraySettings s = new TraySettings();
    s.setUrl( "https://tray.internal:8443" );
    s.setToken( "t" );
    s.setWorkerId( "w1" );
    s.setAdvertisedUrl( "https://worker-01.internal:8081" );
    s.setServerRunsOnly( only );
    s.setPentahoServers( "https://pentaho.internal:8443/pentaho/" );
    return TrayConfig.resolve( Map.of(), s, new SlaveServer( "worker-01", "h", "8081", null, null ), null );
  }

  @Test
  public void aServerOnlyWorkerRegistersWithItsKeysAndLogsTheFingerprint() throws Exception {
    LogChannelInterface log = mock( LogChannelInterface.class );
    WorkerSnapshot snapshot = new WorkerSnapshot( config( "Y" ), null, List::of );
    TrayRegistrationService.offerRunKeys( config( "Y" ), snapshot, file, log );
    WorkerRunKeys keys = WorkerRunKeys.loadOrCreate( file );
    assertEquals( keys.publicKeys(), snapshot.registration().get( "runKeys" ) );
    assertTrue( ( (List<?>) snapshot.registration().get( "capabilities" ) ).contains( "server-runs-only" ) );
    verify( log ).logBasic( contains( keys.fingerprint() ) );
  }

  @Test
  public void anyOtherWorkerHasNoKeys() throws Exception {
    LogChannelInterface log = mock( LogChannelInterface.class );
    WorkerSnapshot snapshot = new WorkerSnapshot( config( "N" ), null, List::of );
    TrayRegistrationService.offerRunKeys( config( "N" ), snapshot, file, log );
    assertFalse( Files.exists( file ) );
    assertFalse( snapshot.registration().containsKey( "runKeys" ) );
    assertFalse( ( (List<?>) snapshot.registration().get( "capabilities" ) ).contains( "server-runs-only" ) );
  }

  /** It still says that it takes nothing else, so Tray sends it nothing at all. */
  @Test
  public void withoutUsableKeysItRegistersWithoutThem() throws Exception {
    Files.createDirectories( file.getParent() );
    Files.writeString( file, "broken" );
    LogChannelInterface log = mock( LogChannelInterface.class );
    WorkerSnapshot snapshot = new WorkerSnapshot( config( "Y" ), null, List::of );
    TrayRegistrationService.offerRunKeys( config( "Y" ), snapshot, file, log );
    assertFalse( snapshot.registration().containsKey( "runKeys" ) );
    assertTrue( ( (List<?>) snapshot.registration().get( "capabilities" ) ).contains( "server-runs-only" ) );
    verify( log ).logError( contains( "can't take runs of the Pentaho Server" ) );
    verify( log, never() ).logBasic( ArgumentMatchers.anyString() );
  }

  /** CWDI-330: the installation makes the keys first and gets only their fingerprint; existing keys stay. */
  @Test
  public void initPrintsOnlyTheFingerprintAndKeepsExistingKeys() throws Exception {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    assertEquals( 0, WorkerRunKeys.init( file, new java.io.PrintStream( out, true ), new java.io.PrintStream( err ) ) );
    String printed = out.toString( StandardCharsets.UTF_8 ).trim();
    WorkerRunKeys made = WorkerRunKeys.loadOrCreate( file );
    assertEquals( made.fingerprint(), printed );
    assertTrue( printed.matches( "([0-9a-f]{4} ){7}[0-9a-f]{4}" ) );
    assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( file ) ) );

    out.reset();
    assertEquals( 0, WorkerRunKeys.init( file, new java.io.PrintStream( out, true ), new java.io.PrintStream( err ) ) );
    assertEquals( printed, out.toString( StandardCharsets.UTF_8 ).trim() );
    assertEquals( made.publicKeys(), WorkerRunKeys.loadOrCreate( file ).publicKeys() );
    assertEquals( "", err.toString( StandardCharsets.UTF_8 ) );
  }

  @Test
  public void initRefusesAFileThatIsntKeysAndShowsNothingOfIt() throws Exception {
    Files.createDirectories( file.getParent() );
    Files.write( file, "{\"enc\":\"not-a-key-1234\"}".getBytes( StandardCharsets.UTF_8 ) );
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    assertEquals( 1, WorkerRunKeys.init( file, new java.io.PrintStream( out ), new java.io.PrintStream( err, true ) ) );
    assertEquals( "", out.toString( StandardCharsets.UTF_8 ) );
    assertFalse( err.toString( StandardCharsets.UTF_8 ).contains( "not-a-key-1234" ) );
    assertEquals( "{\"enc\":\"not-a-key-1234\"}", Files.readString( file ) );
  }

  @Test
  public void initWantsOneValidWorkerId() {
    java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
    java.io.PrintStream e = new java.io.PrintStream( err, true );
    assertEquals( 2, WorkerRunKeys.init( new String[ 0 ], System.out, e ) );
    assertEquals( 2, WorkerRunKeys.init( new String[] { "../escape" }, System.out, e ) );
    assertEquals( 2, WorkerRunKeys.init( new String[] { "a", "b" }, System.out, e ) );
    assertTrue( err.toString( StandardCharsets.UTF_8 ).contains( "Usage" ) );
  }
}
