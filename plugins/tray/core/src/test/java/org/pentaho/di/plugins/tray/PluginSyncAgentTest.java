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
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.pentaho.di.core.logging.LogChannelInterface;

/** Keeping this worker's plugins in step with Tray (CWDI-366), with a stand-in for the worker and pdi-plugins. */
public class PluginSyncAgentTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  Path work;
  ExecutorService executor;
  final List<String> calls = new CopyOnWriteArrayList<>();
  final Map<String, byte[]> packages = new HashMap<>();
  final Map<String, String> installed = new TreeMap<>();
  final List<Integer> running = new ArrayList<>();
  final List<Map<String, Object>> beats = new CopyOnWriteArrayList<>();
  final Map<String, Integer> cliExit = new HashMap<>();
  volatile Integer exitCode;
  PluginSyncAgent agent;

  @Before
  public void setUp() throws Exception {
    work = Files.createTempDirectory( "plugin-sync-test" );
    executor = Executors.newSingleThreadExecutor();
    agent = new PluginSyncAgent( host(), cli(), work, executor, mock( LogChannelInterface.class ) );
  }

  @After
  public void tearDown() throws Exception {
    executor.shutdownNow();
    try ( var s = Files.walk( work ) ) {
      s.sorted( java.util.Comparator.reverseOrder() ).forEach( p -> p.toFile().delete() );
    }
  }

  PluginSyncAgent.Host host() {
    return new PluginSyncAgent.Host() {
      @Override public Map<String, String> installed() {
        return new TreeMap<>( installed );
      }

      @Override public void download( String sha256, Path target, long maxBytes ) throws Exception {
        calls.add( "download " + sha256.substring( 0, 8 ) );
        Files.write( target, packages.get( sha256 ) );
      }

      @Override public int activeRuns() {
        synchronized ( running ) {
          return running.isEmpty() ? 0 : running.size() == 1 ? running.get( 0 ) : running.remove( 0 );
        }
      }

      @Override public void holdRuns() {
        calls.add( "hold runs" );
      }

      @Override public void releaseRuns() {
        calls.add( "release runs" );
      }

      @Override public boolean drain() {
        calls.add( "drain" );
        return true;
      }

      @Override public boolean reportRuns() {
        calls.add( "report runs" );
        return true;
      }

      @Override public boolean beatNow() {
        beats.add( agent.report() );
        calls.add( "beat " + agent.report().get( "state" ) );
        return true;
      }

      @Override public void stopQuietly() {
        calls.add( "stop quietly" );
      }

      @Override public void exit( int code ) {
        exitCode = code;
      }

      @Override public void sleep( long ms ) throws InterruptedException {
        Thread.sleep( 200 );
        beats.add( agent.report() );
      }
    };
  }

  PluginSyncAgent.Cli cli() {
    return args -> {
      String a = String.join( " ", args.stream().map( x -> x.endsWith( ".hpk" ) ? Path.of( x ).getFileName().toString() : x )
        .toList() );
      calls.add( "cli " + a );
      int code = cliExit.getOrDefault( args.get( 0 ) + " " + ( args.size() > 1 ? Path.of( args.get( 1 ) ).getFileName() : "" ),
        args.get( 0 ).equals( "cancel" ) ? 0 : 3 );
      String json = code == 3 || code == 0 ? "{}" : "{\"refusals\":[{\"reason\":\"SIGNATURE\",\"message\":\"no trusted key signed it\"}]}";
      return new PdiPluginsCli.Result( code, JSON.readTree( json ), "" );
    };
  }

  String publish( String id, String version ) throws Exception {
    byte[] b = ( id + " " + version ).getBytes( StandardCharsets.UTF_8 );
    Path tmp = Files.createTempFile( work, "p", ".hpk" );
    Files.write( tmp, b );
    String sha = PluginSyncAgent.sha256( tmp );
    Files.delete( tmp );
    packages.put( sha, b );
    return "{\"id\":\"" + id + "\",\"version\":\"" + version + "\",\"sha256\":\"" + sha + "\",\"size\":" + b.length
      + ",\"download\":\"/api/v1/workers/w1/plugin-packages/" + sha + "\"}";
  }

  JsonNode directive( String wantedId, boolean removeOthers, String... wanted ) throws Exception {
    return JSON.readTree( "{\"wantedId\":\"" + wantedId + "\",\"removeOthers\":" + removeOthers + ",\"wanted\":["
      + String.join( ",", wanted ) + "]}" );
  }

  void waitUntil( java.util.function.BooleanSupplier done ) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos( 20 );
    while ( !done.getAsBoolean() && System.nanoTime() < end ) {
      Thread.sleep( 50 );
    }
    assertTrue( "timed out: " + calls, done.getAsBoolean() );
  }

  @Test
  public void stagesEveryChangeWaitsForTheRunsAndExitsToRestart() throws Exception {
    installed.put( "cdc-plugin", "1.2.0" );
    installed.put( "old-steps", "1.0.0" );
    synchronized ( running ) {
      running.addAll( List.of( 2, 1, 0 ) );
    }
    agent.onAck( directive( "abc123", true, publish( "cdc-plugin", "1.3.0" ), publish( "new-steps", "1.0.0" ) ) );
    assertEquals( "staging", agent.report().get( "state" ) );
    waitUntil( () -> exitCode != null );

    assertEquals( Integer.valueOf( PluginSyncAgent.RESTART_EXIT_CODE ), exitCode );
    List<String> cli = calls.stream().filter( c -> c.startsWith( "cli" ) ).toList();
    assertEquals( List.of( "cli upgrade cdc-plugin-1.3.0.hpk --yes", "cli install new-steps-1.0.0.hpk --yes",
      "cli remove old-steps --yes" ), cli );
    int hold = calls.indexOf( "hold runs" );
    assertTrue( "runs are held only after staging: " + calls, hold > calls.indexOf( "cli remove old-steps --yes" ) );
    assertTrue( calls.indexOf( "drain" ) > hold );
    assertTrue( "the waiting count is reported", beats.stream().anyMatch( b -> b != null
      && "waiting_for_runs".equals( b.get( "state" ) ) && Integer.valueOf( 2 ).equals( b.get( "waitingRuns" ) ) ) );
    // after the runs: their report, then the last beat says restarting, then a quiet stop and the exit
    List<String> tail = calls.subList( calls.indexOf( "report runs" ), calls.size() );
    assertEquals( List.of( "report runs", "beat restarting", "stop quietly" ), tail );
    assertEquals( "abc123", beats.get( beats.size() - 1 ).get( "wantedId" ) );
    try ( var s = Files.list( work ) ) {
      assertEquals( "the downloads are deleted", 0, s.count() );
    }
  }

  @Test
  public void aRefusedPackageCancelsWhatWasStagedAndTheWorkerGoesOn() throws Exception {
    cliExit.put( "install bad-steps-1.0.0.hpk", 5 );
    agent.onAck( directive( "w1", false, publish( "good-steps", "1.0.0" ), publish( "bad-steps", "1.0.0" ) ) );
    waitUntil( () -> "failed".equals( agent.report().get( "state" ) ) );
    Map<String, Object> r = agent.report();
    assertTrue( r.get( "message" ).toString(), r.get( "message" ).toString().contains( "no trusted key signed it" ) );
    assertTrue( calls.toString(), calls.contains( "cli cancel good-steps" ) );
    assertFalse( "runs are never held", calls.contains( "hold runs" ) );
    assertNull( exitCode );
    // the same wanted set again is not tried again
    int n = calls.size();
    agent.onAck( directive( "w1", false, publish( "good-steps", "1.0.0" ), publish( "bad-steps", "1.0.0" ) ) );
    Thread.sleep( 300 );
    assertEquals( n, calls.size() );
  }

  @Test
  public void anOlderVersionOrADownloadThatDoesntMatchIsAFailure() throws Exception {
    installed.put( "cdc-plugin", "1.3.0" );
    agent.onAck( directive( "older", false, publish( "cdc-plugin", "1.2.0" ) ) );
    waitUntil( () -> "failed".equals( agent.report().get( "state" ) ) );
    assertTrue( agent.report().get( "message" ).toString().contains( "older than the installed 1.3.0" ) );
    assertFalse( calls.stream().anyMatch( c -> c.startsWith( "download" ) ) );

    String good = publish( "x-steps", "1.0.0" );
    String sha = good.replaceAll( ".*\"sha256\":\"([0-9a-f]{64})\".*", "$1" );
    packages.put( sha, "something else".getBytes( StandardCharsets.UTF_8 ) );
    agent.onAck( directive( "tampered", false, good ) );
    waitUntil( () -> "tampered".equals( agent.report().get( "wantedId" ) ) && "failed".equals( agent.report().get( "state" ) ) );
    assertTrue( agent.report().get( "message" ).toString().contains( "isn't the package Tray named" ) );
    assertFalse( calls.stream().anyMatch( c -> c.startsWith( "cli" ) ) );
  }

  @Test
  public void aDirectiveItCantTrustIsIgnored() throws Exception {
    agent.onAck( JSON.readTree( "{\"wantedId\":\"x\",\"wanted\":[{\"id\":\"../etc\",\"version\":\"1.0.0\",\"sha256\":\""
      + "a".repeat( 64 ) + "\",\"size\":10}]}" ) );
    agent.onAck( JSON.readTree( "{\"wantedId\":\"x\",\"wanted\":[{\"id\":\"ok-steps\",\"version\":\"1.0.0\",\"sha256\":\"zz\",\"size\":10}]}" ) );
    agent.onAck( JSON.readTree( "{\"wantedId\":\"x\",\"wanted\":[{\"id\":\"ok-steps\",\"version\":\"1.0.0\",\"sha256\":\""
      + "a".repeat( 64 ) + "\",\"size\":" + ( 2L * 1024 * 1024 * 1024 ) + "}]}" ) );
    agent.onAck( null );
    Thread.sleep( 200 );
    assertNull( agent.report() );
    assertTrue( calls.isEmpty() );
  }

  @Test
  public void versionsCompareAsSemanticVersions() {
    assertTrue( PluginSyncAgent.compare( "1.10.0", "1.9.0" ) > 0 );
    assertTrue( PluginSyncAgent.compare( "1.0.0-rc.1", "1.0.0" ) < 0 );
    assertEquals( 0, PluginSyncAgent.compare( "1.0.0+b1", "1.0.0" ) );
  }

  @Test
  public void theCommandRunsJavaWithoutAShellOnThisPdisLib() {
    PdiPluginsCli cli = new PdiPluginsCli( Path.of( "/opt/jdk/bin/java" ), Path.of( "/opt/di/lib" ), Path.of( "/opt/di/plugins" ) );
    assertEquals( List.of( "/opt/jdk/bin/java", "-cp", "/opt/di/lib" + java.io.File.separator + "*", PdiPluginsCli.MAIN,
      "--pdi", "/opt/di/plugins", "install", "a b; rm -rf /", "--yes", "--json" ),
      cli.command( List.of( "install", "a b; rm -rf /", "--yes" ) ) );
    assertFalse( "no lib folder: no command line", cli.available() );
  }
}
