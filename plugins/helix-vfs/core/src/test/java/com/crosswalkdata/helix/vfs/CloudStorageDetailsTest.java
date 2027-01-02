/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import org.junit.Test;
import org.pentaho.di.connections.annotations.Encrypted;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class CloudStorageDetailsTest {

  private static final String SECRET = "s3cr3t-value-never-shown";

  static CloudStorageDetails s3( String name ) {
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( "s3" );
    d.setContainer( "sales-bucket" );
    d.setPrefix( "/exports/2026/" );
    d.setAuthMethod( "keys" );
    d.settingsMap( Map.of( "accessKey", "AKIATEST", "region", "eu-west-1", "endpoint", "" ) );
    d.secretsMap( Map.of( "secretKey", SECRET ) );
    return d;
  }

  @Test
  public void settingsAndSecretsAreKeptApartAndEmptyValuesDropped() {
    CloudStorageDetails d = s3( "sales" );
    assertEquals( Map.of( "accessKey", "AKIATEST", "region", "eu-west-1" ), d.settingsMap() );
    assertEquals( Map.of( "secretKey", SECRET ), d.secretsMap() );
    assertFalse( d.getSettings().contains( SECRET ) );
  }

  @Test
  public void eachSecretIsAnEncryptedFieldOfItsOwnAndTheSettingsAreNot() throws Exception {
    for ( String name : CloudStorageDetails.SECRET_NAMES ) {
      assertNotNull( name, CloudStorageDetails.class.getDeclaredField( name ).getAnnotation( Encrypted.class ) );
    }
    // the earlier JSON value: decoded by the class itself, never written
    assertNull( CloudStorageDetails.class.getDeclaredField( "secrets" ).getAnnotation( Encrypted.class ) );
    assertNull( CloudStorageDetails.class.getDeclaredField( "settings" ).getAnnotation( Encrypted.class ) );
  }

  @Test
  public void settingTheSecretsPutsEachInItsFieldAndDropsTheEarlierJson() {
    CloudStorageDetails d = s3( "sales" );
    d.setSecrets( "{\"secretKey\":\"earlier\"}" );
    assertTrue( d.hasEarlierSecrets() );
    assertEquals( Map.of( "secretKey", SECRET ), d.secretsMap() );   // its own field wins
    d.secretsMap( Map.of( "secretKey", SECRET, "sessionToken", "token-value-1234" ) );
    assertFalse( d.hasEarlierSecrets() );
    assertEquals( SECRET, d.getSecretKey() );
    assertEquals( "token-value-1234", d.getSessionToken() );
    assertThrows( IllegalArgumentException.class, () -> d.secretsMap( Map.of( "apiToken", "x" ) ) );
    // CWBA-1046: SMB's password has its own encrypted field
    d.secretsMap( Map.of( "password", "share-password-1234" ) );
    assertEquals( "share-password-1234", d.getPassword() );
    assertNull( d.getSecretKey() );
    assertEquals( Map.of( "password", "share-password-1234" ), d.secretsMap() );
  }

  @Test
  public void toStringNamesTheSecretsButNeverTheirValues() {
    String s = s3( "sales" ).toString();
    assertFalse( s, s.contains( SECRET ) );
    assertTrue( s, s.contains( "secretKey" ) );
  }

  @Test
  public void theLibrarysConnectionHasNoSecretAndATrimmedPrefix() throws Exception {
    VfsConnection c = s3( "sales" ).toVfsConnection();
    assertEquals( "s3", c.type() );
    assertEquals( "sales", c.name() );
    assertEquals( "sales-bucket", c.container() );
    assertEquals( VfsPath.of( "exports/2026" ), c.prefix() );
    assertEquals( "keys", c.authMethod() );
    assertFalse( c.settings().containsValue( SECRET ) );
    assertEquals( "vfsc", s3( "x" ).getType() );
  }

  @Test
  public void theDialogNamesEverySignInMethodOfTheBundledStores() {
    for ( io.github.rmansoor.vfs.VfsProvider p : java.util.List.of( new io.github.rmansoor.vfs.s3.S3Provider(),
      new io.github.rmansoor.vfs.azure.AzureProvider(), new io.github.rmansoor.vfs.gcs.GcsProvider() ) ) {
      for ( String m : p.authMethods() ) {
        org.junit.Assert.assertNotEquals( p.type() + " " + m, m, CloudStorageComposite.authLabel( m ) );
      }
    }
    org.junit.Assert.assertEquals( "newMethod", CloudStorageComposite.authLabel( "newMethod" ) );
  }
}
