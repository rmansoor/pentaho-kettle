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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.pentaho.di.plugins.tray.StubTray.await;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

/** Finishing the running work before Carte stops (CWDI-181), against a stub Tray. */
public class GracefulStopTest {

  private final List<WorkerSnapshot.Run> runs = new CopyOnWriteArrayList<>();
  private StubTray tray;
  private LogChannelInterface log;
  private TrayRegistrationService service;

  @BeforeClass
  public static void initEncr() throws Exception {
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void aRegisteredWorker() throws Exception {
    RunGate.reset();
    tray = new StubTray();
    log = mock( LogChannelInterface.class );
    service = service( tray.url() );
    service.start();
    assertTrue( await( () -> !tray.heartbeats().isEmpty(), 3000 ) );
  }

  @After
  public void tearDown() {
    service.stop();
    tray.close();
    RunGate.reset();
  }

  private TrayRegistrationService service( String url ) throws Exception {
    TraySettings s = new TraySettings();
    s.setUrl( url );
    s.setToken( "t" );
    s.setWorkerId( "w1" );
    s.setWorkerSecret( "worker-secret-0123456789" );
    TrayConfig config = TrayConfig.resolve( Map.of(), s, new SlaveServer( "w1", "w1.internal", "8081", null, null ), null );
    return new TrayRegistrationService( config, new WorkerSnapshot( config, null, () -> runs ),
      new TrayClient( config, "test" ), Executors.newSingleThreadScheduledExecutor(), new Backoff( 20, 200, new Random( 1 ) ),
      log, TimeUnit.MILLISECONDS, null );
  }

  private static WorkerSnapshot.Run run( String status, String trayJobId ) {
    return new WorkerSnapshot.Run( "c1", "job", "load_dw", status, null, null, null, trayJobId );
  }

  private Thread stopInBackground( long waitMs, long reportMs ) {
    Thread t = new Thread( () -> new GracefulStop( service, log, waitMs, reportMs ).run() );
    t.start();
    return t;
  }

  private long stop( long waitMs, long reportMs ) {
    long start = System.nanoTime();
    new GracefulStop( service, log, waitMs, reportMs ).run();
    return TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - start );
  }

  private boolean deregistered() {
    return tray.count( "DELETE", "/workers/w1" ) == 1;
  }

  /** The last status Tray was told for the run before the worker deregistered. */
  private String lastReported() {
    String status = null;
    for ( StubTray.Request r : tray.requests ) {
      if ( r.method.equals( "DELETE" ) ) {
        break;
      }
      if ( r.path.endsWith( "/heartbeat" ) && r.body.path( "runs" ).size() > 0 ) {
        status = r.body.path( "runs" ).get( 0 ).path( "status" ).asText();
      }
    }
    return status;
  }

  @Test
  public void drainsWaitsForTheRunReportsItsEndAndDeregisters() throws Exception {
    runs.add( run( "Running", "job-1" ) );
    Thread t = stopInBackground( 20_000, 5_000 );
    assertTrue( await( () -> tray.count( "POST", "/workers/w1/drain" ) == 1, 3000 ) );
    assertFalse( "no new runs meanwhile", RunGate.enter() );
    Thread.sleep( 1500 );
    assertTrue( t.isAlive() );
    assertFalse( deregistered() );

    runs.set( 0, run( "Finished", "job-1" ) );
    t.join( 5000 );
    assertFalse( t.isAlive() );
    assertTrue( deregistered() );
    assertEquals( "Finished", lastReported() );
    assertEquals( "worker-secret-0123456789", tray.requests.stream().filter( r -> r.path.endsWith( "/drain" ) )
      .findFirst().get().secret );
  }

  /** With heartbeats every 15 s, the next one would usually come too late to say how the last run ended. */
  @Test
  public void theEndOfTheLastRunDoesntWaitForTheNextHeartbeat() throws Exception {
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"heartbeatSeconds\":600000,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    runs.add( run( "Running", "job-1" ) );
    assertTrue( await( () -> service.getHeartbeatSeconds() == 600000 && "Running".equals( lastReported() ), 3000 ) );
    Thread t = stopInBackground( 20_000, 5_000 );
    Thread.sleep( 500 );
    runs.set( 0, run( "Finished", "job-1" ) );
    t.join( 6000 );
    assertFalse( t.isAlive() );
    assertEquals( "Finished", lastReported() );
  }

  @Test
  public void aRunTrayDidntStartCountsToo() throws Exception {
    runs.add( run( "Running", null ) );
    Thread t = stopInBackground( 20_000, 5_000 );
    Thread.sleep( 1500 );
    assertTrue( t.isAlive() );
    runs.clear();
    t.join( 5000 );
    assertTrue( deregistered() );
  }

  @Test
  public void aRunBeingStartedWhenTheStopBeginsIsWaitedFor() throws Exception {
    assertTrue( RunGate.enter() );
    Thread t = stopInBackground( 20_000, 5_000 );
    Thread.sleep( 1500 );
    assertTrue( t.isAlive() );
    runs.add( run( "Running", "job-1" ) );
    RunGate.leave();
    Thread.sleep( 1500 );
    assertTrue( t.isAlive() );
    runs.set( 0, run( "Finished", "job-1" ) );
    t.join( 5000 );
    assertEquals( "Finished", lastReported() );
  }

  @Test
  public void theLimitWinsOverARunThatNeverEndsAndNamesIt() {
    runs.add( run( "Running", "job-1" ) );
    long took = stop( 1500, 5_000 );
    assertTrue( took + " ms", took >= 1400 && took < 4000 );
    assertTrue( deregistered() );
    verify( log ).logError( contains( "Cut off: job 'load_dw' (c1)" ) );
  }

  @Test
  public void withNothingRunningItStopsSoon() {
    long took = stop( 60_000, 5_000 );
    assertTrue( took + " ms", took < 5000 );
    assertTrue( deregistered() );
  }

  @Test
  public void anOlderTrayMeansStoppingAtOnceAsBefore() {
    tray.onDrain = r -> new StubTray.Reply( 403, "{\"error\":\"forbidden\",\"message\":\"This token can't call this endpoint.\"}" );
    runs.add( run( "Running", "job-1" ) );
    long took = stop( 60_000, 5_000 );
    assertTrue( took + " ms", took < 5000 );
    assertTrue( deregistered() );
    verify( log ).logBasic( contains( "This Tray is too old" ) );
  }

  @Test
  public void aTrayThatIsDownDoesntStopTheRunFromFinishingNorTheStop() throws Exception {
    runs.add( run( "Running", "job-1" ) );
    tray.close();
    Thread t = stopInBackground( 30_000, 1_500 );
    Thread.sleep( 2000 );
    assertTrue( "still waiting for the run", t.isAlive() );
    runs.set( 0, run( "Finished", "job-1" ) );
    long end = System.nanoTime();
    t.join( 15_000 );
    assertFalse( t.isAlive() );
    assertTrue( TimeUnit.NANOSECONDS.toSeconds( System.nanoTime() - end ) < 12 );
    verify( log ).logError( contains( "Tray didn't confirm how the last runs ended" ) );
  }

  @Test
  public void aTrayThatHangsCantHoldUpTheStop() {
    tray.onDrain = r -> {
      sleep( 8_000 ); // longer than the worker waits for an answer
      return new StubTray.Reply( 200, "{}" );
    };
    runs.add( run( "Running", "job-1" ) );
    long took = stop( 1500, 1_000 );
    assertTrue( took + " ms", took < 12_000 ); // the limit, then deregistering with its own few seconds
  }

  @Test
  public void aWorkerTrayGaveUpRegistersAndDrainsAgain() throws Exception {
    runs.add( run( "Running", "job-1" ) );
    long registrations = tray.count( "POST", "/workers" );
    tray.onDrain = r -> tray.count( "POST", "/workers" ) > registrations
      ? new StubTray.Reply( 200, "{}" ) : new StubTray.Reply( 404, "{\"error\":\"unknown_worker\"}" );
    Thread t = stopInBackground( 20_000, 5_000 );
    assertTrue( await( () -> tray.count( "POST", "/workers" ) > registrations
      && tray.count( "POST", "/workers/w1/drain" ) >= 2, 6000 ) );
    runs.set( 0, run( "Finished", "job-1" ) );
    t.join( 5000 );
    assertEquals( "Finished", lastReported() );
    assertTrue( deregistered() );
  }

  private static void sleep( long ms ) {
    try {
      Thread.sleep( ms );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
  }
}
