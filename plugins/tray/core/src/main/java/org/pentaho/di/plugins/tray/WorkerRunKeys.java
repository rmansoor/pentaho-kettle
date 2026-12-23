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

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pentaho.di.core.Const;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * This worker's two P-256 key pairs for runs of the Pentaho Server: one to receive a run's package, one to sign the
 * request for it. The private halves stay in a file only its owner can read, next to the worker id; Tray gets the public
 * ones. An administrator approves them by their fingerprint, so they are made once and never replaced by themselves: a
 * file that can't be read is an error, not a reason for new keys.
 */
public final class WorkerRunKeys {

  public static final String FILE_NAME = "tray-run-keys";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
  private static final int SIZE = 32;

  private final KeyPair encryption;
  private final KeyPair signing;

  private WorkerRunKeys( KeyPair encryption, KeyPair signing ) {
    this.encryption = encryption;
    this.signing = signing;
  }

  /** {@code $KETTLE_HOME/.kettle/tray-run-keys-<worker>}: several Cartes can share one Kettle home. */
  public static Path fileInKettleHome( String workerId ) {
    return Paths.get( Const.getKettleDirectory(), FILE_NAME + "-" + ServerRunFiles.fileName( workerId ) );
  }

  /**
   * The keys in the file; made and saved first when there is no file.
   *
   * @throws IOException when the file can't be read, isn't a pair of keys, or can't be written
   */
  public static WorkerRunKeys loadOrCreate( Path file ) throws IOException {
    try {
      if ( Files.exists( file ) ) {
        closeToOthers( file );
        return read( file );
      }
      KeyPairGenerator generator = KeyPairGenerator.getInstance( "EC" );
      generator.initialize( new ECGenParameterSpec( "secp256r1" ) );
      WorkerRunKeys keys = new WorkerRunKeys( generator.generateKeyPair(), generator.generateKeyPair() );
      keys.save( file );
      return keys;
    } catch ( GeneralSecurityException e ) {
      throw new IOException( "this Java can't make P-256 keys (" + e.getClass().getSimpleName() + ")" );
    }
  }

  /**
   * CWDI-330: makes the keys of a worker installed with the Pentaho Server before its first start, and prints their
   * fingerprint, which the installation writes into Tray's {@code tray.bundled-worker.fingerprint}, so Tray approves
   * exactly these keys once by itself. Run it with the worker's KETTLE_HOME and classpath:
   * {@code java -cp <worker classpath> org.pentaho.di.plugins.tray.WorkerRunKeys <worker id>}.
   * Keys that exist are kept and their fingerprint printed. Only the fingerprint goes to standard output; the keys
   * stay in the owner-only file. Exit code 0, 1 when the keys can't be read or made, 2 when the arguments are wrong.
   */
  public static void main( String[] args ) {
    System.exit( init( args, System.out, System.err ) );
  }

  static int init( String[] args, java.io.PrintStream out, java.io.PrintStream err ) {
    if ( args.length != 1 || !TrayConfig.WORKER_ID.matcher( args[ 0 ] ).matches() ) {
      err.println( "Usage: WorkerRunKeys <worker id>  (letters, digits, '.', '_' and '-', at most 128)" );
      return 2;
    }
    return init( fileInKettleHome( args[ 0 ] ), out, err );
  }

  static int init( Path file, java.io.PrintStream out, java.io.PrintStream err ) {
    try {
      out.println( loadOrCreate( file ).fingerprint() );
      return 0;
    } catch ( IOException e ) {
      err.println( "The worker's keys in " + file + " can't be used: " + e.getMessage() );
      return 1;
    }
  }

  /** For tests: the contract's example worker. */
  static WorkerRunKeys of( JsonNode enc, JsonNode sig ) throws GeneralSecurityException {
    return new WorkerRunKeys( pair( enc ), pair( sig ) );
  }

  private static WorkerRunKeys read( Path file ) throws IOException {
    // No cause and no quote of the content in any message: it holds the private keys.
    try {
      JsonNode n = JSON.readTree( Files.readAllBytes( file ) );
      return of( n.get( "enc" ), n.get( "sig" ) );
    } catch ( com.fasterxml.jackson.core.JsonProcessingException | GeneralSecurityException | RuntimeException e ) {
      throw new IOException( "the file doesn't hold two P-256 key pairs" );
    }
  }

  private void save( Path file ) throws IOException {
    Map<String, Object> both = new LinkedHashMap<>();
    both.put( "enc", withPrivatePart( encryption ) );
    both.put( "sig", withPrivatePart( signing ) );
    if ( file.getParent() != null ) {
      Files.createDirectories( file.getParent() );
    }
    Path tmp = file.resolveSibling( file.getFileName() + ".tmp" );
    Files.deleteIfExists( tmp );
    try {
      Files.createFile( tmp, PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
    } catch ( UnsupportedOperationException notPosix ) {
      Files.createFile( tmp );
    }
    Files.write( tmp, JSON.writeValueAsBytes( both ), StandardOpenOption.TRUNCATE_EXISTING );
    Files.move( tmp, file, StandardCopyOption.ATOMIC_MOVE );
  }

  private static void closeToOthers( Path file ) throws IOException {
    try {
      Set<PosixFilePermission> mine = EnumSet.of( PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE );
      if ( !mine.containsAll( Files.getPosixFilePermissions( file ) ) ) {
        Files.setPosixFilePermissions( file, mine );
      }
    } catch ( UnsupportedOperationException notPosix ) {
      // Windows: the folder's own rights apply
    }
  }

  /** The public keys as Tray wants them: JWKs with {@code use} "enc" and "sig". */
  public List<Map<String, Object>> publicKeys() {
    return List.of( jwk( encryption, "enc" ), jwk( signing, "sig" ) );
  }

  /** What an administrator compares with Tray before approving: the same rule as Tray's. */
  public String fingerprint() {
    return fingerprint( id( encryption ), id( signing ) );
  }

  static String fingerprint( String encryptionKeyId, String signingKeyId ) {
    StringBuilder hex = new StringBuilder();
    for ( byte b : sha256( "helix-worker-keys:" + encryptionKeyId + ":" + signingKeyId ) ) {
      hex.append( String.format( "%02x", b ) );
    }
    return hex.substring( 0, 32 ).replaceAll( "(.{4})(?!$)", "$1 " );
  }

  public String encryptionKeyId() {
    return id( encryption );
  }

  public String signingKeyId() {
    return id( signing );
  }

  ECPrivateKey encryptionKey() {
    return (ECPrivateKey) encryption.getPrivate();
  }

  /** An ES256 signature as JWS has it: r and s, 32 bytes each. */
  byte[] sign( byte[] text ) throws GeneralSecurityException {
    Signature s = Signature.getInstance( "SHA256withECDSAinP1363Format" );
    s.initSign( signing.getPrivate() );
    s.update( text );
    return s.sign();
  }

  private static Map<String, Object> jwk( KeyPair pair, String use ) {
    ECPoint w = ( (ECPublicKey) pair.getPublic() ).getW();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "kty", "EC" );
    m.put( "crv", "P-256" );
    m.put( "x", text( w.getAffineX() ) );
    m.put( "y", text( w.getAffineY() ) );
    m.put( "use", use );
    m.put( "kid", id( pair ) );
    return m;
  }

  private static Map<String, Object> withPrivatePart( KeyPair pair ) {
    ECPoint w = ( (ECPublicKey) pair.getPublic() ).getW();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "x", text( w.getAffineX() ) );
    m.put( "y", text( w.getAffineY() ) );
    m.put( "d", text( ( (ECPrivateKey) pair.getPrivate() ).getS() ) );
    return m;
  }

  private static KeyPair pair( JsonNode n ) throws GeneralSecurityException {
    AlgorithmParameters p = AlgorithmParameters.getInstance( "EC" );
    p.init( new ECGenParameterSpec( "secp256r1" ) );
    ECParameterSpec curve = p.getParameterSpec( ECParameterSpec.class );
    KeyFactory f = KeyFactory.getInstance( "EC" );
    KeyPair pair = new KeyPair(
      f.generatePublic( new ECPublicKeySpec( new ECPoint( number( n, "x" ), number( n, "y" ) ), curve ) ),
      f.generatePrivate( new ECPrivateKeySpec( number( n, "d" ), curve ) ) );
    // Both halves belong together, or Tray would approve a key this worker doesn't have.
    byte[] probe = { 1, 2, 3 };
    Signature s = Signature.getInstance( "SHA256withECDSA" );
    s.initSign( pair.getPrivate() );
    s.update( probe );
    byte[] signed = s.sign();
    s.initVerify( pair.getPublic() );
    s.update( probe );
    if ( !s.verify( signed ) ) {
      throw new GeneralSecurityException( "the halves don't match" );
    }
    return pair;
  }

  private static BigInteger number( JsonNode n, String field ) {
    return new BigInteger( 1, Base64.getUrlDecoder().decode( n.get( field ).asText() ) );
  }

  private static String text( BigInteger n ) {
    byte[] raw = n.toByteArray();
    byte[] fixed = new byte[SIZE];
    int from = Math.max( 0, raw.length - SIZE );
    System.arraycopy( raw, from, fixed, SIZE - ( raw.length - from ), raw.length - from );
    return B64.encodeToString( fixed );
  }

  private static String id( KeyPair pair ) {
    ECPoint w = ( (ECPublicKey) pair.getPublic() ).getW();
    return thumbprint( text( w.getAffineX() ), text( w.getAffineY() ) );
  }

  /** RFC 7638. */
  static String thumbprint( String x, String y ) {
    return B64.encodeToString( sha256( "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}" ) );
  }

  private static byte[] sha256( String s ) {
    try {
      return MessageDigest.getInstance( "SHA-256" ).digest( s.getBytes( StandardCharsets.UTF_8 ) );
    } catch ( GeneralSecurityException e ) {
      throw new IllegalStateException( e );
    }
  }

  /** Never the keys. */
  @Override
  public String toString() {
    return "WorkerRunKeys[" + fingerprint() + "]";
  }
}
