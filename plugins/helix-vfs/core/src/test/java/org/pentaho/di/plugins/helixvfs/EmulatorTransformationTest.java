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

import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.azure.AzureProvider;
import io.github.rmansoor.vfs.gcs.GcsProvider;
import io.github.rmansoor.vfs.s3.S3Provider;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.trans.TransMeta;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * The acceptance run of CWBA-395, against emulators: a transformation reads a CSV from, and writes one to, Amazon S3
 * (MinIO), Azure Blob Storage (Azurite) and Google Cloud Storage (fake-gcs-server), and copies across stores. Every
 * output goes to a new folder: in an object store a folder exists only while something is in it, and PDI's file
 * output creates its folder and then wants it to exist (the library remembers folders made through it). Skipped
 * without Docker, unless {@code helixvfs.emulators.required=true} (as in CI), which fails it instead.
 * <p>
 * The emulators' credentials are made up for each run; they are test values only.
 */
public class EmulatorTransformationTest {

  private static final String CSV = "name,amount\nalpha,1\nbeta,22\ngamma,333\n";
  private static final String MINIO_USER = "helixvfs-test";
  private static final String MINIO_SECRET = randomText( 24 );
  private static final String AZURITE_ACCOUNT = "helixvfstest";
  /** Azurite takes its accounts and their keys (base64) from AZURITE_ACCOUNTS. */
  private static final String AZURITE_KEY = randomText( 64 );

  private static String randomText( int bytes ) {
    byte[] b = new byte[ bytes ];
    new java.security.SecureRandom().nextBytes( b );
    return java.util.Base64.getEncoder().encodeToString( b );
  }

  /** A folder no run has written to yet. */
  private static final String RUN = "run-" + System.nanoTime();
  private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();
  private static HttpServer tokens;
  private static ConnectionManager connections;
  private static String gcsKey;
  /** A piece of the service account's private key, to look for in logs. */
  private static String gcsKeyPiece = "-";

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
    assumeTrue( "Docker is not available: the emulator runs are skipped.", docker );
    connections = Pipelines.start();
    StorageTypes.use( new S3Provider(), new AzureProvider(), new GcsProvider() );

    // the images the storage library's own tests use
    GenericContainer<?> minio = new GenericContainer<>( DockerImageName.parse( "bitnamilegacy/minio:2025.7.23-debian-12-r5" ) )
      .withEnv( "MINIO_ROOT_USER", MINIO_USER ).withEnv( "MINIO_ROOT_PASSWORD", MINIO_SECRET )
      .withExposedPorts( 9000 )
      // the image starts MinIO, stops it after its setup and starts it again: wait for the second start
      .waitingFor( new WaitAllStrategy( WaitAllStrategy.Mode.WITH_MAXIMUM_OUTER_TIMEOUT )
        .withStrategy( Wait.forLogMessage( "(?s).*\\*\\* Starting MinIO \\*\\*.*", 1 ) )
        .withStrategy( Wait.forHttp( "/minio/health/live" ).forPort( 9000 ) )
        .withStartupTimeout( Duration.ofMinutes( 3 ) ) );
    GenericContainer<?> azurite = new GenericContainer<>( DockerImageName.parse( "mcr.microsoft.com/azure-storage/azurite:3.35.0" ) )
      .withEnv( "AZURITE_ACCOUNTS", AZURITE_ACCOUNT + ":" + AZURITE_KEY )
      .withCommand( "azurite-blob", "--blobHost", "0.0.0.0", "--skipApiVersionCheck", "--loose" )
      .withExposedPorts( 10000 )
      .waitingFor( Wait.forLogMessage( ".*successfully listens on.*", 1 ).withStartupTimeout( Duration.ofMinutes( 3 ) ) );
    GenericContainer<?> gcs = new GenericContainer<>( DockerImageName.parse( "fsouza/fake-gcs-server:1.56.1" ) )
      .withCommand( "-scheme", "http", "-port", "4443", "-backend", "memory", "-log-level", "warn" )
      .withExposedPorts( 4443 )
      .waitingFor( Wait.forHttp( "/storage/v1/b" ).forPort( 4443 ).withStartupTimeout( Duration.ofMinutes( 3 ) ) );
    for ( GenericContainer<?> c : List.of( minio, azurite, gcs ) ) {
      c.start();
      CONTAINERS.add( c );
    }

    // the stores and their connections, saved in PDI's store as a user of Spoon would
    String s3Endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort( 9000 );
    save( "minio", "s3", "pdi-e2e", "keys",
      Map.of( "accessKey", MINIO_USER, "endpoint", s3Endpoint, "region", "us-east-1", "pathStyleAccess", "true" ),
      Map.of( "secretKey", MINIO_SECRET ) );
    String azEndpoint = "http://" + azurite.getHost() + ":" + azurite.getMappedPort( 10000 ) + "/" + AZURITE_ACCOUNT;
    save( "azurite", "azure", "pdi-e2e", AzureProvider.AUTH_SHARED_KEY,
      Map.of( "accountName", AZURITE_ACCOUNT, "endpoint", azEndpoint ), Map.of( "sharedKey", AZURITE_KEY ) );
    String gcsBase = "http://" + gcs.getHost() + ":" + gcs.getMappedPort( 4443 );
    send( "PUT", gcsBase + "/_internal/config", "{\"externalUrl\":\"" + gcsBase + "\"}" );
    send( "POST", gcsBase + "/storage/v1/b?project=pdi-e2e", "{\"name\":\"pdi-e2e\"}" );
    gcsKey = serviceAccountKey();
    save( "fakegcs", "gcs", "pdi-e2e", GcsProvider.AUTH_SERVICE_ACCOUNT, Map.of( "endpoint", gcsBase ),
      Map.of( "serviceAccountKey", gcsKey ) );

    // the S3 bucket and the Azure container, made with the connections themselves where the store allows it
    createBucket( s3Endpoint );
    createContainer( azEndpoint );
  }

  @AfterClass
  public static void stop() {
    CONTAINERS.forEach( GenericContainer::stop );
    if ( tokens != null ) {
      tokens.stop( 0 );
    }
  }

  /**
   * Saves the connection with each secret as a variable (as a user without PDI's AES password encoder does). The
   * variables are set on the runs only, as the Load Secrets job entry sets them for its job: the run resolves them.
   */
  private static void save( String name, String type, String container, String auth, Map<String, String> settings,
                            Map<String, String> secrets ) {
    Map<String, String> references = new java.util.LinkedHashMap<>();
    secrets.forEach( ( k, v ) -> {
      String variable = "HELIXVFS_E2E_" + name.toUpperCase() + "_" + k.toUpperCase();
      Pipelines.RUN_VARIABLES.put( variable, v );
      references.put( k, "${" + variable + "}" );
    } );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( type );
    d.setContainer( container );
    d.setAuthMethod( auth );
    d.settingsMap( settings );
    d.secretsMap( references );
    assertEquals( List.of(), CloudStorageConnectionProvider.problems( d ) );
    connections.save( d );
  }

  private void put( String connection, String path, String content ) throws Exception {
    CloudStorageDetails d = (CloudStorageDetails) connections.getConnectionDetails( CloudStorageDetails.TYPE, connection );
    try ( VfsClient c = StorageTypes.of( d.getStorageType() ).orElseThrow().open( d.toVfsConnection(), SecretStorage.resolve( d.secretsMap(), Pipelines.runVariables() ) ) ) {
      byte[] b = content.getBytes( StandardCharsets.UTF_8 );
      c.write( VfsPath.of( path ), new ByteArrayInputStream( b ), b.length, "text/csv", true );
    }
  }

  private String get( String connection, String path ) throws Exception {
    CloudStorageDetails d = (CloudStorageDetails) connections.getConnectionDetails( CloudStorageDetails.TYPE, connection );
    try ( VfsClient c = StorageTypes.of( d.getStorageType() ).orElseThrow().open( d.toVfsConnection(), SecretStorage.resolve( d.secretsMap(), Pipelines.runVariables() ) );
          InputStream in = c.read( VfsPath.of( path ) ) ) {
      return new String( in.readAllBytes(), StandardCharsets.UTF_8 ).replace( "\r\n", "\n" );
    }
  }

  private void roundTrip( String connection ) throws Exception {
    put( connection, "in/orders.csv", CSV );
    Pipelines.Run trans = Pipelines.run( Pipelines.copyCsv( "vfsc://" + connection + "/in/orders.csv",
      "vfsc://" + connection + "/out/" + RUN + "/orders-copy.csv" ) );
    String log = trans.log;
    assertFalse( log, trans.failed );
    assertEquals( CSV, get( connection, "out/" + RUN + "/orders-copy.csv" ) );
    assertNoSecret( log );
  }

  @Test
  public void s3() throws Exception {
    roundTrip( "minio" );
  }

  @Test
  public void azureBlobStorage() throws Exception {
    roundTrip( "azurite" );
  }

  @Test
  public void googleCloudStorage() throws Exception {
    roundTrip( "fakegcs" );
  }

  @Test
  public void acrossStores() throws Exception {
    put( "minio", "cross/orders.csv", CSV );
    Pipelines.Run toAzure = Pipelines.run( Pipelines.copyCsv( "vfsc://minio/cross/orders.csv", "vfsc://azurite/cross/from-s3.csv" ) );
    assertFalse( toAzure.log, toAzure.failed );
    Pipelines.Run toGcs = Pipelines.run( Pipelines.copyCsv( "vfsc://azurite/cross/from-s3.csv", "vfsc://fakegcs/cross/from-azure.csv" ) );
    assertFalse( toGcs.log, toGcs.failed );
    assertEquals( CSV, get( "fakegcs", "cross/from-azure.csv" ) );
  }

  @Test
  public void aWrongSecretFailsWithoutShowingIt() throws Exception {
    String wrong = "definitely-not-the-secret-key-42";
    save( "minio-wrong", "s3", "pdi-e2e", "keys",
      Map.of( "accessKey", MINIO_USER, "endpoint", "http://" + CONTAINERS.get( 0 ).getHost() + ":"
        + CONTAINERS.get( 0 ).getMappedPort( 9000 ), "region", "us-east-1", "pathStyleAccess", "true" ),
      Map.of( "secretKey", wrong ) );
    put( "minio", "wrong/orders.csv", CSV );
    TransMeta meta = Pipelines.copyCsv( "vfsc://minio-wrong/wrong/orders.csv", "vfsc://minio/wrong/out.csv" );
    Pipelines.Run trans = Pipelines.run( meta );
    assertTrue( trans.log, trans.failed );
    String log = trans.log;
    assertFalse( log, log.contains( wrong ) );
    assertNoSecret( log );
    assertNoSecret( meta.getXML() );
  }

  private static void assertNoSecret( String text ) {
    for ( String secret : List.of( MINIO_SECRET, AZURITE_KEY, gcsKeyPiece ) ) {
      assertFalse( "a secret is in the text", text.contains( secret ) );
    }
  }

  // ------------------------------------------------------------------ store setup (the emulators' own APIs)

  private static void createBucket( String endpoint ) throws Exception {
    // MinIO: an unsigned PUT is refused, so use the library's own client through a connection to the store's root
    software.amazon.awssdk.services.s3.S3Client s3 = software.amazon.awssdk.services.s3.S3Client.builder()
      .endpointOverride( URI.create( endpoint ) ).region( software.amazon.awssdk.regions.Region.US_EAST_1 )
      .forcePathStyle( true )
      .credentialsProvider( software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
        software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create( MINIO_USER, MINIO_SECRET ) ) )
      .httpClient( software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient.create() )
      .build();
    try ( s3 ) {
      s3.createBucket( b -> b.bucket( "pdi-e2e" ) );
    }
  }

  private static void createContainer( String endpoint ) {
    new com.azure.storage.blob.BlobServiceClientBuilder().endpoint( endpoint )
      .credential( new com.azure.storage.common.StorageSharedKeyCredential( AZURITE_ACCOUNT, AZURITE_KEY ) )
      .buildClient().createBlobContainerIfNotExists( "pdi-e2e" );
  }

  private static void send( String method, String url, String json ) throws Exception {
    HttpRequest r = HttpRequest.newBuilder( URI.create( url ) ).header( "Content-Type", "application/json" )
      .method( method, HttpRequest.BodyPublishers.ofString( json ) ).build();
    HttpResponse<String> a = HttpClient.newHttpClient().send( r, HttpResponse.BodyHandlers.ofString() );
    if ( a.statusCode() >= 300 && a.statusCode() != 409 ) {
      throw new IllegalStateException( method + " " + url + " answered " + a.statusCode() );
    }
  }

  /**
   * fake-gcs-server checks no credentials, but Google's SDK first trades the service account key for a token at the
   * key's {@code token_uri}: a local endpoint here that hands out a dummy token.
   */
  private static String serviceAccountKey() throws Exception {
    tokens = HttpServer.create( new InetSocketAddress( "127.0.0.1", 0 ), 0 );
    tokens.createContext( "/token", x -> {
      x.getRequestBody().readAllBytes();
      byte[] b = "{\"access_token\":\"dummy-token\",\"expires_in\":3600,\"token_type\":\"Bearer\"}".getBytes( StandardCharsets.UTF_8 );
      x.getResponseHeaders().add( "Content-Type", "application/json" );
      x.sendResponseHeaders( 200, b.length );
      x.getResponseBody().write( b );
      x.close();
    } );
    tokens.start();
    KeyPairGenerator g = KeyPairGenerator.getInstance( "RSA" );
    g.initialize( 2048 );
    KeyPair pair = g.generateKeyPair();
    String pem = "-----BEGIN PRIVATE KEY-----\n"
      + Base64.getMimeEncoder( 64, "\n".getBytes( StandardCharsets.US_ASCII ) ).encodeToString( pair.getPrivate().getEncoded() )
      + "\n-----END PRIVATE KEY-----\n";
    gcsKeyPiece = pem.substring( 100, 160 );
    return "{\"type\":\"service_account\",\"project_id\":\"pdi-e2e\",\"private_key_id\":\"pdi-e2e-key\","
      + "\"private_key\":\"" + pem.replace( "\n", "\\n" ) + "\",\"client_email\":\"pdi-e2e@pdi-e2e.iam.gserviceaccount.com\","
      + "\"client_id\":\"1234567890\",\"token_uri\":\"http://127.0.0.1:" + tokens.getAddress().getPort() + "/token\"}";
  }
}
