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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pentaho.di.plugins.tray.StubTray.await;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

import com.fasterxml.jackson.databind.JsonNode;

public class TrayRegistrationServiceTest {

  private StubTray tray;
  private LogChannelInterface log;
  private ScheduledExecutorService executor;
  private final List<WorkerSnapshot.Run> runs = new CopyOnWriteArrayList<>();
  private TrayRegistrationService service;
  private TrayWorkerSecretStore secretStore;

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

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
    when( log.isDetailed() ).thenReturn( true );
    executor = Executors.newSingleThreadScheduledExecutor();
    secretStore = new TrayWorkerSecretStore( tmp.getRoot().toPath().resolve( TrayWorkerSecretStore.FILE_NAME ) );
  }

  @After
  public void tearDown() {
    if ( service != null ) {
      service.stop();
    }
    executor.shutdownNow();
    tray.close();
  }

  private TrayConfig config( String url, boolean failOnError ) throws KettleException {
    TraySettings s = new TraySettings();
    s.setUrl( url );
    s.setToken( "reg-token" );
    s.setWorkerId( "w1" );
    s.setSlots( "4" );
    s.setLabels( "region=eu-west" );
    s.setFailOnError( failOnError ? "Y" : "N" );
    return TrayConfig.resolve( Map.of(), s, new SlaveServer( "worker-01", "worker-01.internal", "8081", null,
      null ), null );
  }

  private TrayRegistrationService service( TrayConfig config ) {
    WorkerSnapshot snapshot = new WorkerSnapshot( config, new SlaveServer( "worker-01", "h", "8081", null, null ),
      () -> runs );
    service = new TrayRegistrationService( config, snapshot, new TrayClient( config, "10.1-test" ), executor,
      new Backoff( 20, 200, new Random( 7 ) ), log, TimeUnit.MILLISECONDS, secretStore );
    return service;
  }

  private static WorkerSnapshot.Run run( String id, String status ) {
    return new WorkerSnapshot.Run( id, "job", "load_dw", status, null, Instant.parse( "2026-12-08T10:00:00Z" ), null,
      null );
  }

  @Test
  public void registersThenSendsHeartbeats() throws Exception {
    service( config( tray.url(), false ) ).start();

    assertTrue( await( () -> tray.heartbeats().size() >= 3, 3000 ) );
    assertEquals( TrayRegistrationService.State.REGISTERED, service.getState() );

    StubTray.Request reg = tray.requests.get( 0 );
    assertEquals( "POST /api/v1/workers", reg.toString() );
    assertEquals( "Bearer reg-token", reg.authorization );
    assertEquals( "w1", reg.body.path( "workerId" ).asText() );
    assertEquals( "worker-01", reg.body.path( "name" ).asText() );
    assertEquals( "http://worker-01.internal:8081", reg.body.path( "advertisedUrl" ).asText() );
    assertEquals( 4, reg.body.path( "slots" ).asInt() );
    assertEquals( "eu-west", reg.body.path( "labels" ).path( "region" ).asText() );
    assertTrue( reg.body.path( "cpuCores" ).asInt() >= 1 );
    assertTrue( reg.body.hasNonNull( "startedAt" ) );

    List<StubTray.Request> beats = tray.heartbeats();
    assertEquals( "/api/v1/workers/w1/heartbeat", beats.get( 0 ).path );
    assertEquals( "Bearer reg-token", beats.get( 0 ).authorization );
    assertEquals( 0, beats.get( 0 ).body.path( "seq" ).asLong() );
    assertEquals( 1, beats.get( 1 ).body.path( "seq" ).asLong() );
    JsonNode metrics = beats.get( 0 ).body.path( "metrics" );
    assertTrue( metrics.path( "heapMaxBytes" ).asLong() > 0 );
    assertTrue( metrics.has( "threadCount" ) );
    assertEquals( 0, metrics.path( "slotsInUse" ).asInt() );
  }

  /** CWDI-451: the worker ran out of memory before this start; Tray hears it once, then the marker goes. */
  @Test
  public void aMarkerIsSentWithTheRegistrationAndRemovedOnceTrayTookIt() throws Exception {
    java.nio.file.Path marker = tmp.getRoot().toPath().resolve( "tray-worker.oom" );
    java.nio.file.Files.write( marker, new byte[ 0 ] );
    Instant at = Instant.parse( "2026-12-08T10:00:20Z" );
    java.nio.file.Files.setLastModifiedTime( marker, java.nio.file.attribute.FileTime.from( at ) );
    TrayConfig config = config( tray.url(), false );
    WorkerSnapshot snapshot = new WorkerSnapshot( config, new SlaveServer( "worker-01", "h", "8081", null, null ),
      () -> runs );
    snapshot.setOutOfMemoryMarker( new OutOfMemoryMarker( marker, Instant.parse( "2026-12-08T10:01:00Z" ) ) );
    service = new TrayRegistrationService( config, snapshot, new TrayClient( config, "10.1-test" ), executor,
      new Backoff( 20, 200, new Random( 7 ) ), log, TimeUnit.MILLISECONDS, secretStore );
    service.start();

    assertTrue( await( () -> tray.heartbeats().size() >= 1, 3000 ) );
    JsonNode exit = tray.requests.get( 0 ).body.path( "lastExit" );
    assertEquals( "out_of_memory", exit.path( "reason" ).asText() );
    assertEquals( at.toString(), exit.path( "at" ).asText() );
    assertTrue( "removed once Tray took it", await( () -> !java.nio.file.Files.exists( marker ), 3000 ) );
  }

  @Test
  public void runsAreReportedOnceTrayAcknowledgesThem() throws Exception {
    runs.add( run( "c1", "Running" ) );
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> tray.heartbeats().size() >= 2, 3000 ) );

    List<StubTray.Request> beats = tray.heartbeats();
    assertEquals( 1, beats.get( 0 ).body.path( "runs" ).size() );
    assertEquals( "c1", beats.get( 0 ).body.path( "runs" ).get( 0 ).path( "carteId" ).asText() );
    assertEquals( 1, beats.get( 0 ).body.path( "metrics" ).path( "slotsInUse" ).asInt() );
    assertEquals( "acknowledged: not sent again", 0, beats.get( 1 ).body.path( "runs" ).size() );

    runs.set( 0, run( "c1", "Finished" ) );
    int before = tray.heartbeats().size();
    assertTrue( await( () -> tray.heartbeats().size() >= before + 1, 3000 ) );
    JsonNode next = tray.heartbeats().get( before ).body;
    assertEquals( "Finished", next.path( "runs" ).get( 0 ).path( "status" ).asText() );
  }

  @Test
  public void aLostHeartbeatIsResent() throws Exception {
    runs.add( run( "c1", "Running" ) );
    AtomicInteger beatNo = new AtomicInteger();
    tray.onHeartbeat = r -> beatNo.getAndIncrement() == 0
      ? new StubTray.Reply( 503, "" )
      : new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\",\"heartbeatSeconds\":50,"
        + "\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> tray.heartbeats().size() >= 3, 3000 ) );

    List<StubTray.Request> beats = tray.heartbeats();
    assertEquals( 1, beats.get( 0 ).body.path( "runs" ).size() );
    assertEquals( "resent after the failed beat", 1, beats.get( 1 ).body.path( "runs" ).size() );
    assertEquals( 0, beats.get( 2 ).body.path( "runs" ).size() );
  }

  @Test
  public void a404RegistersAgainAndResendsEveryRun() throws Exception {
    runs.add( run( "c1", "Running" ) );
    AtomicInteger beatNo = new AtomicInteger();
    tray.onHeartbeat = r -> beatNo.incrementAndGet() == 2
      ? new StubTray.Reply( 404, "{\"error\":\"unknown_worker\",\"message\":\"No worker w1; register again.\"}" )
      : new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"heartbeatSeconds\":50,\"acceptedSeq\":"
        + r.body.path( "seq" ).asLong() + "}" );
    service( config( tray.url(), false ) ).start();

    assertTrue( await( () -> tray.count( "POST", "/workers" ) >= 2 && tray.heartbeats().size() >= 3, 3000 ) );
    List<StubTray.Request> beats = tray.heartbeats();
    assertEquals( 1, beats.get( 0 ).body.path( "runs" ).size() );
    assertEquals( "after re-registering, runs are reported again", 1, beats.get( 2 ).body.path( "runs" ).size() );
    verify( log ).logBasic( "Tray no longer knows this worker; registering again" );
  }

  /**
   * CWDI-433: while Tray is unreachable, heartbeats are retried no less often than the heartbeat interval, so a worker
   * reports again soon after Tray is back (its runs, including ones that ended meanwhile) instead of after a long
   * back-off that outlasts its lease.
   */
  @Test
  public void heartbeatRetriesWaitNoLongerThanTheHeartbeatInterval() throws Exception {
    AtomicInteger beatNo = new AtomicInteger();
    tray.onHeartbeat = r -> beatNo.incrementAndGet() <= 5
      ? new StubTray.Reply( 503, "{\"error\":\"down\"}" )
      : new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"heartbeatSeconds\":50,\"acceptedSeq\":"
        + r.body.path( "seq" ).asLong() + "}" );
    TrayConfig config = config( tray.url(), false );
    WorkerSnapshot snapshot = new WorkerSnapshot( config, new SlaveServer( "worker-01", "h", "8081", null, null ),
      () -> runs );
    // a back-off that alone would wait 1 to 2 s before the first retry
    service = new TrayRegistrationService( config, snapshot, new TrayClient( config, "10.1-test" ), executor,
      new Backoff( 2_000, 300_000, new Random( 7 ) ), log, TimeUnit.MILLISECONDS, secretStore );
    service.start();

    assertTrue( "5 failed beats and a good one within 1.5 s at a 50 ms interval",
      await( () -> tray.heartbeats().size() >= 6, 1500 ) );
  }

  @Test
  public void anUnreachableTrayIsRetriedAndNeverStopsCarte() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    tray.onRegister = r -> attempts.incrementAndGet() <= 3
      ? new StubTray.Reply( 503, "{\"error\":\"down\"}" )
      : new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"leaseSeconds\":60,\"heartbeatSeconds\":50}" );

    service( config( tray.url(), false ) ).start(); // returns at once, no exception
    assertTrue( await( () -> service.getState() == TrayRegistrationService.State.REGISTERED, 3000 ) );
    assertEquals( 4, tray.count( "POST", "/workers" ) );

    ArgumentCaptor<String> errors = ArgumentCaptor.forClass( String.class );
    verify( log, atLeastOnce() ).logError( errors.capture() );
    assertEquals( "the same failure is an error only once", 1, errors.getAllValues().size() );
    assertTrue( errors.getValue(), errors.getValue().contains( "HTTP 503" ) );
    assertTrue( errors.getValue(), errors.getValue().contains( "Carte keeps running" ) );
  }

  @Test
  public void aClosedPortIsReportedAsUnreachable() throws Exception {
    String deadUrl = tray.url();
    tray.close();
    service( config( deadUrl, false ) ).start();
    ArgumentCaptor<String> errors = ArgumentCaptor.forClass( String.class );
    assertTrue( await( () -> {
      try {
        verify( log, atLeastOnce() ).logError( anyString() );
        return true;
      } catch ( AssertionError e ) {
        return false;
      }
    }, 3000 ) );
    verify( log, atLeastOnce() ).logError( errors.capture() );
    assertTrue( errors.getValue(), errors.getValue().contains( "unreachable" ) );
    assertEquals( TrayRegistrationService.State.REGISTERING, service.getState() );
  }

  @Test
  public void stopDeregistersOnce() throws Exception {
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> service.getState() == TrayRegistrationService.State.REGISTERED, 3000 ) );

    service.stop();
    service.stop();
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
    assertEquals( "Bearer reg-token", tray.requests.stream().filter( r -> r.method.equals( "DELETE" ) ).findFirst()
      .get().authorization );
    assertEquals( TrayRegistrationService.State.STOPPED, service.getState() );

    int after = tray.requests.size();
    Thread.sleep( 200 );
    assertEquals( "no heartbeats after stop", after, tray.requests.size() );
  }

  @Test
  public void stopWithoutARegistrationSendsNoDelete() throws Exception {
    tray.onRegister = r -> new StubTray.Reply( 503, "" );
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> tray.count( "POST", "/workers" ) >= 1, 3000 ) );
    service.stop();
    assertEquals( 0, tray.count( "DELETE", "" ) );
  }

  @Test
  public void stopGivesUpQuicklyWhenTrayHangs() throws Exception {
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> service.getState() == TrayRegistrationService.State.REGISTERED, 3000 ) );
    tray.onDelete = r -> {
      try {
        Thread.sleep( 10_000 );
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
      }
      return new StubTray.Reply( 204, "" );
    };
    long start = System.nanoTime();
    service.stop();
    long ms = TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - start );
    assertTrue( "stop took " + ms + " ms", ms < 7_000 );
    verify( log ).logBasic( org.mockito.ArgumentMatchers.startsWith( "Couldn't deregister from Tray" ) );
  }

  @Test
  public void failOnErrorThrowsWhenTheFirstRegistrationFails() throws Exception {
    tray.onRegister = r -> new StubTray.Reply( 401, "{\"error\":\"unauthorized\",\"message\":\"Missing or invalid bearer token.\"}" );
    service( config( tray.url(), true ) );
    try {
      service.start();
      fail( "expected start to fail" );
    } catch ( KettleException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "fail_on_error is Y" ) );
      assertTrue( e.getMessage(), e.getMessage().contains( "HTTP 401 (unauthorized: Missing or invalid bearer token.)" ) );
    }
    assertEquals( TrayRegistrationService.State.STOPPED, service.getState() );
    assertTrue( executor.isShutdown() );
  }

  @Test
  public void failOnErrorRegistersBeforeReturning() throws Exception {
    service( config( tray.url(), true ) ).start();
    assertEquals( TrayRegistrationService.State.REGISTERED, service.getState() );
    assertTrue( await( () -> tray.heartbeats().size() >= 1, 3000 ) );
  }

  @Test
  public void followsTheIntervalAndDrainRequestsTrayReturns() throws Exception {
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"DRAINING\",\"desiredState\":\"DRAINING\","
      + "\"heartbeatSeconds\":30,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> "DRAINING".equals( service.getDesiredState() ), 3000 ) );
    assertEquals( 30, service.getHeartbeatSeconds() );
    verify( log ).logBasic( org.mockito.ArgumentMatchers.startsWith( "Tray is draining this worker" ) );
    assertFalse( tray.heartbeats().isEmpty() );
  }

  // ---- CWDI-341: Tray hears of a run's end at once.

  /**
   * The first heartbeat 50 ms after registering, then a regular one only every 60 s (the tests' unit is milliseconds,
   * so 60,000 of them): every later heartbeat within a test is an early one.
   */
  private void slowHeartbeats() {
    tray.onRegister = r -> new StubTray.Reply( 200, "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\","
      + "\"leaseSeconds\":60,\"heartbeatSeconds\":50}" );
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"leaseSeconds\":60,\"heartbeatSeconds\":60000,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
  }

  /** Starts with one heartbeat sent and acknowledged, carrying the given runs. */
  private void registeredWithSlowHeartbeats() throws Exception {
    slowHeartbeats();
    service( config( tray.url(), false ) ).start();
    assertTrue( await( () -> tray.heartbeats().size() == 1, 3000 ) );
    Thread.sleep( 100 );
    assertEquals( "only one regular heartbeat so far", 1, tray.heartbeats().size() );
  }

  @Test
  public void anEndedRunIsReportedAtOnceAndTheRegularHeartbeatFollowsLater() throws Exception {
    runs.add( run( "c1", "Running" ) );
    registeredWithSlowHeartbeats();
    assertEquals( 1, tray.heartbeats().get( 0 ).body.path( "metrics" ).path( "slotsInUse" ).asInt() );

    runs.set( 0, run( "c1", "Finished" ) );
    long ended = System.currentTimeMillis();
    service.runEnded( () -> true );
    assertTrue( await( () -> tray.heartbeats().size() == 2, 2000 ) );
    assertTrue( "within a second, not 60", System.currentTimeMillis() - ended < 1000 );
    JsonNode beat = tray.heartbeats().get( 1 ).body;
    assertEquals( "Finished", beat.path( "runs" ).get( 0 ).path( "status" ).asText() );
    assertEquals( 0, beat.path( "metrics" ).path( "slotsInUse" ).asInt() );
    Thread.sleep( 300 );
    assertEquals( "no extra heartbeats after it", 2, tray.heartbeats().size() );
  }

  @Test
  public void theHeartbeatWaitsUntilKettleCallsTheRunEnded() throws Exception {
    runs.add( run( "c1", "Running" ) );
    registeredWithSlowHeartbeats();

    AtomicBoolean settled = new AtomicBoolean();
    service.runEnded( settled::get );
    Thread.sleep( 300 );
    assertEquals( "not before Kettle says so", 1, tray.heartbeats().size() );

    runs.set( 0, run( "c1", "Finished" ) );
    settled.set( true );
    assertTrue( await( () -> tray.heartbeats().size() == 2, 2000 ) );
    assertEquals( "Finished", tray.heartbeats().get( 1 ).body.path( "runs" ).get( 0 ).path( "status" ).asText() );
  }

  @Test
  public void runsThatEndInTheSameMillisecondShareOneHeartbeat() throws Exception {
    runs.add( run( "c1", "Running" ) );
    runs.add( run( "c2", "Running" ) );
    registeredWithSlowHeartbeats();
    assertEquals( 2, tray.heartbeats().get( 0 ).body.path( "metrics" ).path( "slotsInUse" ).asInt() );

    runs.set( 0, run( "c1", "Finished" ) );
    runs.set( 1, run( "c2", "Finished (with errors)" ) );
    service.runEnded( () -> true );
    service.runEnded( () -> true );
    assertTrue( await( () -> tray.heartbeats().size() == 2, 2000 ) );
    Thread.sleep( 300 );
    assertEquals( "one heartbeat for both", 2, tray.heartbeats().size() );
    JsonNode beat = tray.heartbeats().get( 1 ).body;
    assertEquals( 2, beat.path( "runs" ).size() );
    assertEquals( 0, beat.path( "metrics" ).path( "slotsInUse" ).asInt() );
  }

  @Test
  public void aRunThatNeverSettlesIsLeftToTheRegularHeartbeat() throws Exception {
    runs.add( run( "c1", "Running" ) );
    registeredWithSlowHeartbeats();
    service.runEnded( () -> false );
    Thread.sleep( TrayRegistrationService.END_BEAT_WAIT_MS + 500 );
    assertEquals( 1, tray.heartbeats().size() );
  }

  // ---- CWDI-366: keeping this worker's plugins in step

  @Test
  public void thePluginsInTheAckReachTheAgentTheDownloadCarriesTheSecretAndTheNextBeatSaysHowItWent()
    throws Exception {
    byte[] pkg = "the cdc-plugin 1.3.0 package".getBytes( java.nio.charset.StandardCharsets.UTF_8 );
    java.nio.file.Path tmp = java.nio.file.Files.createTempFile( "pkg", ".hpk" );
    java.nio.file.Files.write( tmp, pkg );
    String sha = PluginSyncAgent.sha256( tmp );
    java.nio.file.Files.delete( tmp );
    String plugins = "{\"wantedId\":\"abc123\",\"removeOthers\":false,\"wanted\":[{\"id\":\"cdc-plugin\","
      + "\"version\":\"1.3.0\",\"sha256\":\"" + sha + "\",\"size\":" + pkg.length + ",\"download\":\"/elsewhere\"}]}";
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"heartbeatSeconds\":50,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + ",\"plugins\":" + plugins + "}" );
    tray.onPackage = r -> new StubTray.Reply( 200, new String( pkg, java.nio.charset.StandardCharsets.UTF_8 ) );
    TrayRegistrationService s = service( config( tray.url(), false ) );
    java.nio.file.Path work = java.nio.file.Files.createTempDirectory( "sync" );
    java.util.List<String> staged = new java.util.concurrent.CopyOnWriteArrayList<>();
    PluginSyncAgent.Host real = s.host();
    PluginSyncAgent.Host host = new PluginSyncAgent.Host() {
      @Override public java.util.Map<String, String> installed() {
        return java.util.Map.of( "cdc-plugin", "1.2.0" );
      }

      @Override public void download( String sha256, java.nio.file.Path target, long maxBytes ) throws Exception {
        real.download( sha256, target, maxBytes );
        staged.add( new String( java.nio.file.Files.readAllBytes( target ), java.nio.charset.StandardCharsets.UTF_8 ) );
      }

      @Override public int activeRuns() {
        return 0;
      }

      @Override public void holdRuns() {
      }

      @Override public void releaseRuns() {
      }

      @Override public boolean drain() {
        return true;
      }

      @Override public boolean reportRuns() {
        return true;
      }

      @Override public boolean beatNow() {
        return true;
      }

      @Override public void stopQuietly() {
      }

      @Override public void exit( int code ) {
        throw new AssertionError( "no exit expected" );
      }

      @Override public void sleep( long ms ) {
      }
    };
    PdiPluginsCli.Result refused = new PdiPluginsCli.Result( 5, StubTray.JSON.readTree(
      "{\"refusals\":[{\"reason\":\"SIGNATURE\",\"message\":\"no trusted key signed it\"}]}" ), "" );
    s.pluginSync( new PluginSyncAgent( host, args -> refused, work,
      java.util.concurrent.Executors.newSingleThreadExecutor(), log ) );
    s.start();

    assertTrue( await( () -> tray.heartbeats().stream().anyMatch( h -> "failed".equals(
      h.body.path( "pluginSync" ).path( "state" ).asText() ) ), 5000 ) );
    StubTray.Request get = tray.requests.stream().filter( r -> r.method.equals( "GET" ) ).findFirst().orElseThrow();
    assertEquals( "the path is the worker's own, not the one in the ack", "/api/v1/workers/w1/plugin-packages/" + sha,
      get.path );
    assertEquals( "Bearer reg-token", get.authorization );
    assertEquals( "the worker secret goes with it", StubTray.ISSUED_SECRET, get.secret );
    assertEquals( java.util.List.of( "the cdc-plugin 1.3.0 package" ), staged );
    StubTray.Request beat = tray.heartbeats().stream().filter( h -> h.body.has( "pluginSync" ) ).reduce( ( a, b ) -> b )
      .orElseThrow();
    assertEquals( "abc123", beat.body.path( "pluginSync" ).path( "wantedId" ).asText() );
    assertTrue( beat.body.path( "pluginSync" ).path( "message" ).asText().contains( "no trusted key signed it" ) );
  }

  @Test
  public void aStagedUpdateEndsWithAQuietStopAndExitCode75ThroughTheServicesExiter() throws Exception {
    byte[] pkg = "the cdc-plugin 1.3.0 package".getBytes( java.nio.charset.StandardCharsets.UTF_8 );
    java.nio.file.Path tmp = java.nio.file.Files.createTempFile( "pkg", ".hpk" );
    java.nio.file.Files.write( tmp, pkg );
    String sha = PluginSyncAgent.sha256( tmp );
    java.nio.file.Files.delete( tmp );
    String plugins = "{\"wantedId\":\"abc123\",\"removeOthers\":false,\"wanted\":[{\"id\":\"cdc-plugin\","
      + "\"version\":\"1.3.0\",\"sha256\":\"" + sha + "\",\"size\":" + pkg.length + "}]}";
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"heartbeatSeconds\":50,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + ",\"plugins\":" + plugins + "}" );
    tray.onPackage = r -> new StubTray.Reply( 200, new String( pkg, java.nio.charset.StandardCharsets.UTF_8 ) );
    TrayRegistrationService s = service( config( tray.url(), false ) );
    java.util.List<Integer> exits = new java.util.concurrent.CopyOnWriteArrayList<>();
    s.exiter( exits::add );
    PluginSyncAgent.Host real = s.host();
    // the service's own download, last beat, quiet stop and exit; the run bookkeeping is faked (no runs here)
    PluginSyncAgent.Host host = new PluginSyncAgent.Host() {
      @Override public java.util.Map<String, String> installed() {
        return java.util.Map.of( "cdc-plugin", "1.2.0" );
      }

      @Override public void download( String sha256, java.nio.file.Path target, long maxBytes ) throws Exception {
        real.download( sha256, target, maxBytes );
      }

      @Override public int activeRuns() {
        return 0;
      }

      @Override public void holdRuns() {
      }

      @Override public void releaseRuns() {
      }

      @Override public boolean drain() {
        return true;
      }

      @Override public boolean reportRuns() {
        return true;
      }

      @Override public boolean beatNow() {
        return real.beatNow();
      }

      @Override public void stopQuietly() {
        real.stopQuietly();
      }

      @Override public void exit( int code ) {
        real.exit( code );
      }

      @Override public void sleep( long ms ) throws InterruptedException {
        real.sleep( Math.min( ms, 100 ) );
      }
    };
    PdiPluginsCli.Result staged = new PdiPluginsCli.Result( 3, StubTray.JSON.readTree( "{}" ), "" );
    s.pluginSync( new PluginSyncAgent( host, args -> staged, java.nio.file.Files.createTempDirectory( "sync" ),
      java.util.concurrent.Executors.newSingleThreadExecutor(), log ) );
    s.start();

    assertTrue( await( () -> !exits.isEmpty(), 10000 ) );
    assertEquals( "the code the worker package's service restarts on", java.util.List.of( 75 ), exits );
    assertTrue( "the last beat says restarting", tray.heartbeats().stream().anyMatch( h -> "restarting".equals(
      h.body.path( "pluginSync" ).path( "state" ).asText() ) ) );
    assertEquals( "a quiet stop: no deregister", 0, tray.count( "DELETE", "" ) );
  }
}
