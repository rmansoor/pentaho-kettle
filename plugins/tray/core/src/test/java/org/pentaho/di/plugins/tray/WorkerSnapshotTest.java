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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

public class WorkerSnapshotTest {

  private final List<WorkerSnapshot.Run> runs = new ArrayList<>();
  private WorkerSnapshot snapshot;

  @BeforeClass
  public static void initEncr() throws KettleException {
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void setUp() throws Exception {
    TraySettings s = new TraySettings();
    s.setUrl( "http://tray:8070" );
    s.setToken( "t" );
    s.setWorkerId( "w1" );
    TrayConfig config = TrayConfig.resolve( Map.of(), s,
      new SlaveServer( "worker-01", "worker-01.internal", "8081", null, null ), null );
    snapshot = new WorkerSnapshot( config, new SlaveServer( "worker-01", "h", "8081", null, null ), () -> runs );
  }

  @Test
  public void runLogIsAdvertisedOnlyWhenTheWorkerWouldServeIt() throws Exception {
    assertFalse( "http", capabilities( "http://w:8081", null ).contains( "run-log" ) );
    assertFalse( "http", capabilities( "http://w:8081", null ).contains( "run-details" ) );
    assertTrue( "https", capabilities( "https://w:8081", null ).contains( "run-log" ) );
    assertTrue( "https", capabilities( "https://w:8081", null ).contains( "run-details" ) );
    assertTrue( "http, allowed", capabilities( "http://w:8081", "Y" ).contains( "run-log" ) );
    assertTrue( "http, allowed", capabilities( "http://w:8081", "Y" ).contains( "run-details" ) );
    // CWDI-332: rows are data too, so the same rule
    assertFalse( "http", capabilities( "http://w:8081", null ).contains( "rows" ) );
    assertTrue( "https", capabilities( "https://w:8081", null ).contains( "rows" ) );
    assertTrue( "http, allowed", capabilities( "http://w:8081", "Y" ).contains( "rows" ) );
    assertTrue( capabilities( "http://w:8081", null ).containsAll( List.of( "signed-dispatch", "event-relay" ) ) );
  }

  private static List<?> capabilities( String advertisedUrl, String logAllowHttp ) throws Exception {
    TraySettings s = new TraySettings();
    s.setUrl( "http://tray:8070" );
    s.setToken( "t" );
    s.setWorkerId( "w1" );
    s.setAdvertisedUrl( advertisedUrl );
    s.setLogAllowHttp( logAllowHttp );
    return (List<?>) new WorkerSnapshot( TrayConfig.resolve( Map.of(), s, null, null ), null, List::of )
      .registration().get( "capabilities" );
  }

  private static WorkerSnapshot.Run run( String id, String status ) {
    return new WorkerSnapshot.Run( id, "trans", "t-" + id, status, null, Instant.parse( "2026-12-08T10:00:00Z" ),
      null, null );
  }

  @SuppressWarnings( "unchecked" )
  private static List<Map<String, Object>> runsOf( WorkerSnapshot.Beat beat ) {
    return (List<Map<String, Object>>) beat.getBody().get( "runs" );
  }

  @SuppressWarnings( "unchecked" )
  private static int slotsInUse( WorkerSnapshot.Beat beat ) {
    return (Integer) ( (Map<String, Object>) beat.getBody().get( "metrics" ) ).get( "slotsInUse" );
  }

  @Test
  public void seqIncreasesByOne() {
    assertEquals( 0, snapshot.nextHeartbeat().getSeq() );
    assertEquals( 1, snapshot.nextHeartbeat().getSeq() );
  }

  @Test
  public void onlyChangedRunsAreSentOnceAcknowledged() {
    runs.add( run( "a", "Running" ) );
    runs.add( run( "b", "Waiting" ) );
    WorkerSnapshot.Beat first = snapshot.nextHeartbeat();
    assertEquals( 2, runsOf( first ).size() );

    WorkerSnapshot.Beat unacked = snapshot.nextHeartbeat();
    assertEquals( "not acknowledged yet: sent again", 2, runsOf( unacked ).size() );

    snapshot.acknowledge( unacked );
    assertTrue( runsOf( snapshot.nextHeartbeat() ).isEmpty() );

    runs.set( 0, run( "a", "Finished (with errors)" ) );
    List<Map<String, Object>> changed = runsOf( snapshot.nextHeartbeat() );
    assertEquals( 1, changed.size() );
    assertEquals( "a", changed.get( 0 ).get( "carteId" ) );
    assertEquals( "Finished (with errors)", changed.get( 0 ).get( "status" ) );
  }

  @Test
  public void atMost500RunsPerBeatAndTheRestFollow() {
    for ( int i = 0; i < 1200; i++ ) {
      runs.add( run( "r" + i, "Finished" ) );
    }
    int total = 0;
    for ( int beatNo = 0; beatNo < 3; beatNo++ ) {
      WorkerSnapshot.Beat beat = snapshot.nextHeartbeat();
      assertTrue( runsOf( beat ).size() <= WorkerSnapshot.MAX_RUNS_PER_BEAT );
      total += runsOf( beat ).size();
      snapshot.acknowledge( beat );
    }
    assertEquals( 1200, total );
    assertTrue( runsOf( snapshot.nextHeartbeat() ).isEmpty() );
  }

  @Test
  public void purgedRunsAreForgotten() {
    runs.add( run( "a", "Finished" ) );
    WorkerSnapshot.Beat beat = snapshot.nextHeartbeat();
    snapshot.acknowledge( beat );
    runs.clear();
    assertTrue( runsOf( snapshot.nextHeartbeat() ).isEmpty() );
    // A new run that happens to reuse nothing is reported normally.
    runs.add( run( "a", "Finished" ) );
    assertEquals( "the old ack was dropped with the purge", 1, runsOf( snapshot.nextHeartbeat() ).size() );
  }

  @Test
  public void forgetReportedResendsEverything() {
    runs.add( run( "a", "Running" ) );
    snapshot.acknowledge( snapshot.nextHeartbeat() );
    snapshot.forgetReported();
    assertEquals( 1, runsOf( snapshot.nextHeartbeat() ).size() );
  }

  @Test
  public void slotsInUseCountsActiveRunsOnly() {
    runs.add( run( "a", "Running" ) );
    runs.add( run( "b", "Paused" ) );
    runs.add( run( "c", "Waiting" ) );
    runs.add( run( "d", "Finished" ) );
    runs.add( run( "e", "Halting" ) );
    runs.add( run( "f", "Preparing executing" ) );
    runs.add( run( "g", "Initializing" ) );
    assertEquals( 3, slotsInUse( snapshot.nextHeartbeat() ) );
  }

  @Test
  public void runJsonLeavesOutEmptyFields() {
    runs.add( new WorkerSnapshot.Run( "a", "job", "load_dw", "Finished", null,
      Instant.parse( "2026-12-08T10:00:00Z" ), Instant.parse( "2026-12-08T10:03:00Z" ), "q-1" ) );
    Map<String, Object> json = runsOf( snapshot.nextHeartbeat() ).get( 0 );
    assertEquals( "2026-12-08T10:03:00Z", json.get( "endedAt" ) );
    assertEquals( "q-1", json.get( "trayJobId" ) );
    assertFalse( json.containsKey( "error" ) );
  }

  @Test
  public void registrationCarriesTheInstalledPluginsReadOnce() {
    int[] reads = { 0 };
    List<Map<String, Object>> list = List.of( Map.of( "id", "cdc-plugin", "source", "plugin-manager" ) );
    snapshot.setInstalledPlugins( () -> {
      reads[ 0 ]++;
      return list;
    } );
    assertEquals( list, snapshot.registration().get( "plugins" ) );
    assertEquals( list, snapshot.registration().get( "plugins" ) );
    assertEquals( 1, reads[ 0 ] );
  }

  @Test
  public void registrationLeavesOutPluginsThatCantBeRead() {
    snapshot.setInstalledPlugins( () -> null );
    assertFalse( snapshot.registration().containsKey( "plugins" ) );
  }

  @Test
  public void registrationCarriesIdentityAndCapacity() {
    Map<String, Object> reg = snapshot.registration();
    assertEquals( "w1", reg.get( "workerId" ) );
    assertEquals( "worker-01", reg.get( "name" ) );
    assertEquals( "http://worker-01.internal:8081", reg.get( "advertisedUrl" ) );
    assertEquals( Runtime.getRuntime().availableProcessors(), reg.get( "cpuCores" ) );
    assertTrue( reg.get( "pdiVersion" ) instanceof String );
    Instant.parse( (String) reg.get( "startedAt" ) );
  }

  /** CWDI-459: after a soft restart the worker registers as a new process, and says how the restart went. */
  @Test
  public void afterARestartTheRegistrationHasTheNewStartAndTheNote() {
    try {
      Map<String, Object> note = Map.of( "requestedBy", "admin", "at", "2026-12-25T20:00:00Z", "runsNotStopped", 0 );
      WorkerSnapshot.restarted( Instant.parse( "2026-12-25T20:00:00Z" ), note );
      Map<String, Object> r = snapshot.registration();
      assertEquals( "2026-12-25T20:00:00Z", r.get( "startedAt" ) );
      assertEquals( note, r.get( "restart" ) );
      // Offered only when this Carte lets Tray's signed call through (WebServer.TRAY_PATHS)
      assertEquals( TrayRestartServlet.servedHere(), ( (List<?>) r.get( "capabilities" ) ).contains( "worker-restart" ) );
    } finally {
      WorkerSnapshot.restarted( null, null );
    }
    assertFalse( snapshot.registration().containsKey( "restart" ) );
  }
}
