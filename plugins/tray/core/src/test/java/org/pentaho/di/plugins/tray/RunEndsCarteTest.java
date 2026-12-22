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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * On a real Carte (CWDI-341): Tray hears that a run Tray sent has ended at once, not with the next heartbeat, and the
 * end it hears is when the run ended. The regular heartbeat here comes only every 60 s.
 */
public class RunEndsCarteTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private StubTray tray;
  private Process carte;
  private File log;

  @After
  public void stop() throws Exception {
    if ( carte != null ) {
      carte.destroyForcibly().waitFor( 10, TimeUnit.SECONDS );
    }
    if ( tray != null ) {
      tray.close();
    }
  }

  private String log() {
    try {
      return Files.readString( log.toPath() );
    } catch ( java.io.IOException e ) {
      return e.toString();
    }
  }

  private static String resource( String name ) throws Exception {
    return new File( RunEndsCarteTest.class.getResource( name ).toURI() ).getAbsolutePath();
  }

  /** The heartbeat that first reports the run with a status starting with {@code status}, and when it arrived. */
  private JsonNode reported( String status ) {
    for ( StubTray.Request r : tray.heartbeats() ) {
      for ( JsonNode run : r.body.path( "runs" ) ) {
        if ( run.path( "status" ).asText().startsWith( status ) ) {
          return run;
        }
      }
    }
    return null;
  }

  @Test
  public void aFailedRunIsReportedAtOnceWithItsRealEnd() throws Exception {
    tray = new StubTray();
    tray.onRegister = r -> new StubTray.Reply( 200, "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\",\"leaseSeconds\":120,"
      + "\"heartbeatSeconds\":60}" );
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"leaseSeconds\":120,\"heartbeatSeconds\":60,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    int port;
    try ( ServerSocket s = new ServerSocket( 0 ) ) {
      port = s.getLocalPort();
    }
    File config = tmp.newFile( "carte.xml" );
    Files.writeString( config.toPath(), "<slave_config><slaveserver><name>w1</name><hostname>127.0.0.1</hostname><port>"
      + port + "</port><username>u</username><password>p</password><master>N</master></slaveserver></slave_config>" );
    String home = tmp.newFolder( "home" ).getAbsolutePath();
    log = tmp.newFile( "carte.log" );
    ProcessBuilder b = new ProcessBuilder( List.of( System.getProperty( "java.home" ) + "/bin/java", "-Xmx512m",
      "-DKETTLE_HOME=" + home, "-DKETTLE_PLUGIN_BASE_FOLDERS=" + home,
      "-DKETTLE_PLUGIN_CLASSES=" + TrayCarteStartupExtensionPoint.class.getName() + ","
        + TrayTransEndExtensionPoint.class.getName() + "," + TrayJobEndExtensionPoint.class.getName() + ","
        + TrayStepUsageExtensionPoint.class.getName(),
      "-cp", System.getProperty( "surefire.test.class.path", System.getProperty( "java.class.path" ) ),
      CarteChild.class.getName(), config.getAbsolutePath(), "trans", resource( "/runends/fails.ktr" ), "unused",
      tmp.getRoot().getAbsolutePath() + "/unused" ) ).redirectErrorStream( true ).redirectOutput( log );
    b.environment().put( "KETTLE_HOME", home );
    b.environment().put( TrayConfig.ENV_URL, tray.url() );
    b.environment().put( TrayConfig.ENV_TOKEN, "t" );
    b.environment().put( TrayConfig.ENV_WORKER_ID, "w1" );
    b.environment().put( TrayConfig.ENV_WORKER_SECRET, "worker-secret-0123456789" );
    carte = b.start();
    assertTrue( log(), StubTray.await( () -> !carte.isAlive() || log().contains( "CHILD run started" ), 90_000 ) );
    assertTrue( log(), carte.isAlive() );

    // The run fails after about a second; the next regular heartbeat would be a minute after the first.
    assertTrue( "reported within seconds: " + tray.heartbeats().size() + " heartbeats\n" + log(),
      StubTray.await( () -> reported( "Finished" ) != null, 15_000 ) );
    Instant heard = Instant.now();
    JsonNode run = reported( "Finished" );
    assertEquals( "Finished (with errors)", run.path( "status" ).asText() );
    assertEquals( "6f1c2d7e-0001-4a1b-8c2d-000000000181", run.path( "trayJobId" ).asText() );
    assertNotNull( run.toString(), run.get( "endedAt" ) );
    Instant started = Instant.parse( run.path( "startedAt" ).asText() );
    Instant ended = Instant.parse( run.path( "endedAt" ).asText() );
    long took = Duration.between( started, ended ).toMillis();
    assertTrue( "the run took about a second: " + took + " ms", took >= 900 && took < 5_000 );
    assertTrue( "Tray heard within a second of the end: " + Duration.between( ended, heard ).toMillis() + " ms",
      Duration.between( ended, heard ).toMillis() < 1_000 );
    // CWDI-368: the end report carries what the run's step threads used.
    JsonNode usage = run.path( "usage" );
    assertTrue( run.toString(), usage.path( "cpuMs" ).isIntegralNumber() && usage.path( "cpuMs" ).asLong() >= 0 );
    assertTrue( run.toString(), usage.path( "allocatedBytes" ).asLong() > 0 );
    assertEquals( "the heartbeat that reports it frees the slot", 0,
      tray.heartbeats().stream().filter( r -> r.body.path( "runs" ).toString().contains( "with errors" ) ).findFirst()
        .get().body.path( "metrics" ).path( "slotsInUse" ).asInt() );
  }
}
