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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.pentaho.di.plugins.tray.StubTray.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

/** CWDI-182: the worker keeps the secret Tray issued, or the one its operator set, and sends it on every call. */
public class WorkerSecretTest {

  private static final String OPERATOR_SECRET = "operator-chosen-secret-0123456789";

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private StubTray tray;
  private LogChannelInterface log;
  private TrayWorkerSecretStore store;
  private TrayRegistrationService service;
  private final Map<String, String> env = new HashMap<>();

  @BeforeClass
  public static void initEncr() throws KettleException {
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void setUp() throws Exception {
    tray = new StubTray();
    log = mock( LogChannelInterface.class );
    store = new TrayWorkerSecretStore( tmp.getRoot().toPath().resolve( ".kettle" ).resolve( TrayWorkerSecretStore.FILE_NAME ) );
  }

  @After
  public void tearDown() {
    if ( service != null ) {
      service.stop();
    }
    tray.close();
  }

  private TrayConfig config( String workerSecret ) throws KettleException {
    TraySettings s = new TraySettings();
    s.setUrl( tray.url() );
    s.setToken( "reg-token" );
    s.setWorkerId( "w1" );
    s.setWorkerSecret( workerSecret );
    return TrayConfig.resolve( env, s, new SlaveServer( "worker-01", "worker-01.internal", "8081", null, null ), null );
  }

  private TrayRegistrationService start( TrayConfig config ) throws KettleException {
    if ( service != null ) {
      service.stop();
    }
    service = new TrayRegistrationService( config, new WorkerSnapshot( config, null, java.util.Collections::emptyList ),
      new TrayClient( config, "test" ), Executors.newSingleThreadScheduledExecutor(),
      new Backoff( 20, 200, new Random( 3 ) ), log, TimeUnit.MILLISECONDS, store );
    service.start();
    return service;
  }

  private List<StubTray.Request> calls( String method ) {
    return tray.requests.stream().filter( r -> r.method.equals( method ) ).collect( java.util.stream.Collectors.toList() );
  }

  @Test
  public void anIssuedSecretIsSavedAndSentOnEveryCall() throws Exception {
    start( config( null ) );
    assertTrue( await( () -> tray.heartbeats().size() >= 2, 3000 ) );

    assertNull( "the first registration has no secret yet", calls( "POST" ).get( 0 ).secret );
    assertEquals( StubTray.ISSUED_SECRET, store.read( "w1" ) );
    for ( StubTray.Request beat : tray.heartbeats() ) {
      assertEquals( StubTray.ISSUED_SECRET, beat.secret );
    }
    service.stop();
    assertEquals( StubTray.ISSUED_SECRET, calls( "DELETE" ).get( 0 ).secret );
    verify( log ).logBasic( contains( "Tray issued this worker its secret; saved in" ) );
  }

  @Test
  public void aRestartedCarteRegistersWithItsSavedSecret() throws Exception {
    start( config( null ) );
    assertTrue( await( () -> store.read( "w1" ) != null, 3000 ) );
    service.stop();
    tray.requests.clear();

    start( config( null ) );
    assertTrue( await( () -> !calls( "POST" ).isEmpty(), 3000 ) );
    assertEquals( StubTray.ISSUED_SECRET, calls( "POST" ).get( 0 ).secret );
  }

  @Test
  public void aSavedFileReadableByOthersIsClosedWhenRead() throws Exception {
    assertTrue( store.save( "w1", "a-secret-0123456789abcdef" ) );
    Path file = store.getFile();
    if ( !file.getFileSystem().supportedFileAttributeViews().contains( "posix" ) ) {
      return;
    }
    Files.setPosixFilePermissions( file, PosixFilePermissions.fromString( "rw-r--r--" ) );
    assertEquals( "a-secret-0123456789abcdef", store.read( "w1" ) );
    assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( file ) ) );
  }

  @Test
  public void theSavedFileIsOwnerOnlyAndIgnoredForAnotherWorkerId() throws Exception {
    assertTrue( store.save( "w1", "a-secret-0123456789abcdef" ) );
    Path file = store.getFile();
    if ( file.getFileSystem().supportedFileAttributeViews().contains( "posix" ) ) {
      assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( file ) ) );
    }
    assertEquals( "a-secret-0123456789abcdef", store.read( "w1" ) );
    assertNull( store.read( "w2" ) );
    Files.write( file, "garbage".getBytes( StandardCharsets.UTF_8 ) );
    assertNull( store.read( "w1" ) );
  }

  @Test
  public void anOperatorSecretIsSentFromTheStartAndNeverWritten() throws Exception {
    start( config( OPERATOR_SECRET ) );
    assertTrue( await( () -> tray.heartbeats().size() >= 1, 3000 ) );
    assertEquals( OPERATOR_SECRET, calls( "POST" ).get( 0 ).secret );
    assertEquals( OPERATOR_SECRET, tray.heartbeats().get( 0 ).secret );
    assertFalse( Files.exists( store.getFile() ) );
  }

  @Test
  public void theOperatorSecretMayComeFromTheEnvironmentOrEncrypted() throws Exception {
    env.put( TrayConfig.ENV_WORKER_SECRET, OPERATOR_SECRET );
    assertEquals( OPERATOR_SECRET, config( null ).getWorkerSecret() );
    env.clear();
    assertEquals( OPERATOR_SECRET, config( Encr.encryptPasswordIfNotUsingVariables( OPERATOR_SECRET ) ).getWorkerSecret() );
    try {
      config( "short" );
      fail( "a short secret should be refused" );
    } catch ( KettleException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "worker_secret must be 16 to 256 characters" ) );
    }
    assertFalse( config( OPERATOR_SECRET ).toString().contains( OPERATOR_SECRET ) );
  }

  @Test
  public void aRefusedSecretExplainsWhatToDoAndKeepsTrying() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    tray.onRegister = r -> {
      attempts.incrementAndGet();
      return new StubTray.Reply( 403, "{\"error\":\"worker_secret_mismatch\",\"message\":\"Worker w1 is registered with a different secret.\"}" );
    };
    store.save( "w1", "stale-secret-from-a-lost-volume" );
    start( config( null ) );
    assertTrue( await( () -> attempts.get() >= 3, 3000 ) );
    verify( log, times( 1 ) ).logError( contains( "ask a Tray admin to reset the worker's secret" ) );
    verify( log, atLeastOnce() ).logBasic( contains( "(retrying)" ) );

    // An admin resets the secret: Tray now issues a new one, and the worker carries on with it.
    tray.onRegister = r -> new StubTray.Reply( 200, "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\",\"leaseSeconds\":60,"
      + "\"heartbeatSeconds\":50,\"workerSecret\":\"new-secret-after-reset-0001\"}" );
    assertTrue( await( () -> "new-secret-after-reset-0001".equals( store.read( "w1" ) ), 3000 ) );
    assertTrue( await( () -> tray.heartbeats().stream().anyMatch( b -> "new-secret-after-reset-0001".equals( b.secret ) ), 3000 ) );
  }

  @Test
  public void aHeartbeatRefusedForItsSecretRegistersAgain() throws Exception {
    AtomicInteger beats = new AtomicInteger();
    tray.onHeartbeat = r -> beats.incrementAndGet() == 1
      ? new StubTray.Reply( 403, "{\"error\":\"worker_secret_mismatch\"}" )
      : new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"heartbeatSeconds\":50,\"acceptedSeq\":"
        + r.body.path( "seq" ).asLong() + "}" );
    start( config( null ) );
    assertTrue( await( () -> tray.count( "POST", "/workers" ) >= 2, 3000 ) );
    verify( log ).logBasic( "Tray refused this worker's secret; registering again" );
  }

  @Test
  public void failOnErrorReportsARefusedSecretPlainly() throws Exception {
    tray.onRegister = r -> new StubTray.Reply( 403, "{\"error\":\"worker_secret_required\"}" );
    TraySettings s = new TraySettings();
    s.setUrl( tray.url() );
    s.setToken( "reg-token" );
    s.setWorkerId( "w1" );
    s.setFailOnError( "Y" );
    TrayConfig config = TrayConfig.resolve( env, s, new SlaveServer( "w", "h", "8081", null, null ), null );
    try {
      start( config );
      fail( "expected start to fail" );
    } catch ( KettleException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "Tray already has a worker w1 with a different secret" ) );
    }
  }
}
