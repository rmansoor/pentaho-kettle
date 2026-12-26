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

import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.azure.AzureProvider;
import io.github.rmansoor.vfs.commons.ResolvedConnection;
import io.github.rmansoor.vfs.s3.S3Provider;
import org.apache.commons.vfs2.FileSystemOptions;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;
import org.pentaho.di.metastore.MetaStoreConst;
import org.pentaho.support.encryption.KettleTwoWayPasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Where a connection's secrets end up: the bytes of the saved file, with and without PDI's AES password encoder, for
 * references, and for connections saved by earlier versions of the plugin.
 */
public class SecretStorageTest {

  /** A SAS token of 200 characters and more: a long secret, as an Azure SAS token or a GCS key file is. */
  private static final String SAS = "sv=2025-01-05&ss=b&srt=co&sp=rwdlacx&se=2027-01-01T00:00:00Z&st=2026-01-01T00:00:00Z"
    + "&spr=https&sig=Qm9ndXNTaWduYXR1cmVGb3JUaGVIZWxpeFZmc1Rlc3RzT25seU5vdEFSZWFsT25lQXRBbGxfMDEyMzQ1Njc4OWFiY2RlZg"
    + "VGhpcyBpcyBub3QgYSByZWFsIHRva2VuIGVpdGhlcg%3D%3D";

  private static ConnectionManager connections;

  @BeforeClass
  public static void startPdi() throws Exception {
    connections = Pipelines.start();
  }

  @After
  public void backToPdisOwnEncoder() throws Exception {
    Pipelines.aesOff();
    StorageTypes.use( new S3Provider(), new AzureProvider() );
  }

  private static CloudStorageDetails azure( String name, String sasToken ) {
    StorageTypes.use( new S3Provider(), new AzureProvider() );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( "azure" );
    d.setContainer( "sales" );
    d.setAuthMethod( AzureProvider.AUTH_SAS );
    d.settingsMap( Map.of( "accountName", "helixvfstest" ) );
    d.secretsMap( Map.of( "sasToken", sasToken ) );
    return d;
  }

  private static CloudStorageDetails load( String name ) {
    return (CloudStorageDetails) connections.getConnectionDetails( CloudStorageDetails.TYPE, name );
  }

  /** Fails when any 8 characters of {@code secret} are in {@code file}: as text, or hex- or Base64-decoded. */
  private static void assertNothingOf( String secret, String file ) {
    List<String> readings = new java.util.ArrayList<>( List.of( file ) );
    Matcher hex = Pattern.compile( "[0-9a-fA-F]{16,}" ).matcher( file );
    while ( hex.find() ) {
      String h = hex.group().length() % 2 == 0 ? hex.group() : "0" + hex.group();
      byte[] b = new byte[ h.length() / 2 ];
      for ( int i = 0; i < b.length; i++ ) {
        b[ i ] = (byte) Integer.parseInt( h.substring( 2 * i, 2 * i + 2 ), 16 );
      }
      readings.add( new String( b, StandardCharsets.ISO_8859_1 ) );
    }
    Matcher b64 = Pattern.compile( "[A-Za-z0-9+/]{16,}={0,2}" ).matcher( file );
    while ( b64.find() ) {
      try {
        readings.add( new String( Base64.getDecoder().decode( b64.group() ), StandardCharsets.ISO_8859_1 ) );
      } catch ( IllegalArgumentException notBase64 ) {
        // not Base64 after all
      }
    }
    for ( int i = 0; i + 8 <= secret.length(); i++ ) {
      String window = secret.substring( i, i + 8 );
      for ( String r : readings ) {
        assertFalse( "the saved file shows '" + window + "'", r.contains( window ) );
      }
    }
  }

  @Test
  public void withAesALongSasTokenIsInNoFormInTheSavedFileAndReadsBack() throws Exception {
    Pipelines.aesOn();
    assertTrue( SecretStorage.aesEncoderOn() );
    CloudStorageDetails d = azure( "aes-on", SAS );
    assertEquals( List.of(), CloudStorageConnectionProvider.problems( d ) );
    assertTrue( connections.save( d ) );

    String file = Pipelines.savedFile( "aes-on" );
    assertTrue( file, file.contains( "AES " ) );
    assertNothingOf( SAS, file );
    assertEquals( SAS, load( "aes-on" ).secretsMap().get( "sasToken" ) );
  }

  @Test
  public void withoutAesATypedInSecretIsRefusedAndNeverSaved() throws Exception {
    assertFalse( SecretStorage.aesEncoderOn() );
    CloudStorageDetails d = azure( "aes-off", SAS );
    List<String> problems = CloudStorageConnectionProvider.problems( d );
    assertEquals( problems.toString(), 1, problems.size() );
    assertTrue( problems.get( 0 ), problems.get( 0 ).startsWith( "'sasToken' is typed in, and PDI's AES password encoder is not turned on" ) );
    assertTrue( problems.get( 0 ), problems.get( 0 ).contains( "${MY_SECRET}" ) && problems.get( 0 ).contains( "KETTLE_PASSWORD_ENCODER_PLUGIN=AES" ) );
    assertFalse( problems.get( 0 ).contains( SAS ) );

    // a save that doesn't go through the dialog (a rename, a copy, code): the connection manager calls prepare
    connections.save( d );
    String file = Pipelines.savedFile( "aes-off" );
    assertNothingOf( SAS, file );
    assertNull( load( "aes-off" ).secretsMap().get( "sasToken" ) );
  }

  @Test
  public void aVariableIsSavedAsWrittenAndResolvedWithTheVariablesOfTheRun() throws Exception {
    assertFalse( SecretStorage.aesEncoderOn() );
    CloudStorageDetails d = azure( "by-variable", "${HELIXVFS_TEST_SAS}" );
    assertEquals( List.of(), CloudStorageConnectionProvider.problems( d ) );
    assertTrue( connections.save( d ) );
    assertTrue( Pipelines.savedFile( "by-variable" ).contains( "${HELIXVFS_TEST_SAS}" ) );
    assertEquals( "${HELIXVFS_TEST_SAS}", load( "by-variable" ).secretsMap().get( "sasToken" ) );

    Variables run = new Variables();
    run.initializeVariablesFrom( null );
    run.setVariable( "HELIXVFS_TEST_SAS", SAS );
    FileSystemOptions options = new FileSystemOptions();
    KettleGenericFileSystemConfigBuilder.getInstance().setParameter( options, "VariableSpace", run, "vfsc://by-variable/" );
    ResolvedConnection resolved = new PdiConnectionResolver().resolve( "by-variable", options );
    assertEquals( SAS, resolved.secrets().get( "sasToken" ) );

    // not set where the connection is used: the message names the secret, never a value
    VfsException.InvalidPath unset = assertThrows( VfsException.InvalidPath.class,
      () -> new PdiConnectionResolver().resolve( "by-variable", new FileSystemOptions() ) );
    assertTrue( unset.getMessage(), unset.getMessage().contains( "'sasToken'" ) );
  }

  @Test
  public void aConnectionSavedTheEarlierWayStillWorksAndIsNeverWrittenBackWithPdisOwnEncoder() throws Exception {
    // as the first versions saved it: every secret in one JSON value, encoded by PDI's own encoder
    CloudStorageDetails earlier = azure( "earlier", "x" );
    earlier.secretsMap( Map.of() );
    earlier.setSecrets( new KettleTwoWayPasswordEncoder().encode( "{\"sasToken\":\"" + SAS + "\"}", true ) );
    assertTrue( connections.save( MetaStoreConst.getDefaultMetastoreSupplier().get(), earlier, false ) );
    connections.reset(); // the manager keeps what it read; read the store again

    CloudStorageDetails loaded = load( "earlier" );
    assertTrue( loaded.hasEarlierSecrets() );
    assertEquals( SAS, loaded.secretsMap().get( "sasToken" ) );
    assertEquals( SAS, new PdiConnectionResolver().resolve( "earlier", null ).secrets().get( "sasToken" ) );

    // read while the AES encoder is on (PDI's AES encoder leaves PDI's own encoding alone by default)
    Pipelines.aesOn();
    connections.reset();
    assertEquals( SAS, load( "earlier" ).secretsMap().get( "sasToken" ) );
    Pipelines.aesOff();
    connections.reset();

    // saved again without AES: the earlier value is gone and the typed-in secret isn't written with PDI's own encoder
    connections.save( load( "earlier" ) );
    String file = Pipelines.savedFile( "earlier" );
    assertNothingOf( SAS, file );
    CloudStorageDetails again = load( "earlier" );
    assertFalse( again.hasEarlierSecrets() );
    assertNull( again.secretsMap().get( "sasToken" ) );
  }

  @Test
  public void pdisOwnEncoderLeavesAVariableAsWrittenAsThePluginAssumes() {
    // SecretStorage.isReference must match what PDI's encoder stores as written
    for ( String v : List.of( "${A}", "%%A%%", "prefix-${A}" ) ) {
      assertTrue( v, SecretStorage.isReference( v ) );
      assertEquals( v, Encr.encryptPasswordIfNotUsingVariables( v ) );
    }
    assertFalse( SecretStorage.isReference( "plain" ) );
    assertTrue( new KettleTwoWayPasswordEncoder().encode( "plain", true ).startsWith( Encr.PASSWORD_ENCRYPTED_PREFIX ) );
  }
}
