/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.license;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * CWDI-615: kettle-license embeds the production license public key. Tests sign with the development key, which the
 * test JVM reads first (the development public key is put on the boot class path, root pom
 * {@code pdi.test.license.key.argLine}): a test-only arrangement that no shipped build has.
 */
public class ProductionKeyTest {

  /** The public half of the production license key (X.509 DER), from {@code aws kms get-public-key}. */
  static final String PRODUCTION_KEY_SHA256 = "1d29ff2ad69b76631f36055228fa9bd24f78461e523b74a9340692ac5666cbc0";

  private static final LicensePayload LICENSE = new LicensePayload( UUID.randomUUID(), "Acme Corp", "ce", 0, 0 );

  private static String sha256( byte[] bytes ) throws Exception {
    StringBuilder hex = new StringBuilder();
    for ( byte b : MessageDigest.getInstance( "SHA-256" ).digest( bytes ) ) {
      hex.append( String.format( "%02x", b ) );
    }
    return hex.toString();
  }

  /** The embedded key as it is in the module's sources, which is what the jar carries, whatever the test class path says. */
  private static byte[] embedded() throws Exception {
    File file = new File( System.getProperty( "basedir", "." ),
      "src/main/resources/org/pentaho/di/license/helix-license-public-key.der" );
    assertTrue( "the module embeds " + file, file.isFile() );
    return Files.readAllBytes( file.toPath() );
  }

  @Test
  public void theEmbeddedKeyIsTheProductionKey() throws Exception {
    byte[] der = embedded();
    assertEquals( PRODUCTION_KEY_SHA256, sha256( der ) );
    assertEquals( 91, der.length );
    PublicKey key = LicenseVerifier.publicKey( der );
    assertEquals( "EC", key.getAlgorithm() );
  }

  @Test
  public void aLicenseSignedWithTheDevelopmentKeyIsRefusedByTheProductionKey() throws Exception {
    LicenseVerifier production = new LicenseVerifier( LicenseVerifier.publicKey( embedded() ) );
    Activation signedByDevelopment = Activation.sign( LICENSE, UUID.randomUUID(), 5L, null, TestKeys.devPrivateKey() );
    LicenseValidationResult result = production.verify( signedByDevelopment );
    assertFalse( result.getMessage(), result.isValid() );
    assertEquals( LicenseValidationResult.Status.INVALID_SIGNATURE, result.getStatus() );
  }

  @Test
  public void theTestJvmReadsTheDevelopmentKeyBeforeTheEmbeddedOne() throws Exception {
    Activation signedByDevelopment = Activation.sign( LICENSE, UUID.randomUUID(), 5L, null, TestKeys.devPrivateKey() );
    LicenseValidationResult result = new LicenseVerifier().verify( signedByDevelopment );
    assertTrue( "The default verifier should read the development key in tests: the surefire argLine must carry "
      + "-Xbootclasspath/a:<repo>/license/src/test/dev-key (pdi.test.license.key.argLine in the root pom). "
      + "Running this test from an IDE needs the same VM option. " + result.getMessage(), result.isValid() );
    assertNotEquals( "the development key is not the embedded one", PRODUCTION_KEY_SHA256,
      sha256( TestKeys.devPublicKey().getEncoded() ) );
  }
}
