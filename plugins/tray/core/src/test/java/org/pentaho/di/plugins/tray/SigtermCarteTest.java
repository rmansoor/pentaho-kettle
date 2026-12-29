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
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * SIGTERM to a real Carte in its own JVM while it runs a job that opens files <em>after</em> the signal (CWDI-181).
 * That is the case that breaks when Carte waits in a shutdown hook: Kettle has closed its file layer by then.
 */
public class SigtermCarteTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private StubTray tray;
  private Process carte;
  private File log;
  private Path rows;

  @Before
  public void setUp() throws Exception {
    assumeTrue( "SIGTERM", !System.getProperty( "os.name" ).toLowerCase().contains( "win" ) );
    tray = new StubTray();
    tray.onRegister = r -> new StubTray.Reply( 200,
      "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\",\"leaseSeconds\":60,\"heartbeatSeconds\":1}" );
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"leaseSeconds\":60,\"heartbeatSeconds\":1,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    rows = tmp.getRoot().toPath().resolve( "rows.txt" );
  }

  @After
  public void tearDown() {
    if ( carte != null ) {
      carte.destroyForcibly();
    }
    if ( tray != null ) {
      tray.close();
    }
  }

  private static String resource( String name ) throws Exception {
    return new File( SigtermCarteTest.class.getResource( "/sigterm/" + name ).toURI() ).getAbsolutePath();
  }

  /** The licence Kettle's own tests use, when the build has one (a build with a licence check needs it). */
  static File testLicence() {
    for ( File dir = new File( "" ).getAbsoluteFile(); dir != null; dir = dir.getParentFile() ) {
      File f = new File( dir, "license/src/test/resources/org/pentaho/di/license/dev-unbound.helixact" );
      if ( f.isFile() ) {
        return f;
      }
    }
    return null;
  }

  private void start( String waitSeconds, String kind, String file, String... jvmArgs ) throws Exception {
    File licence = testLicence();
    // no test licence (a build without a licence check, CWDI-547): Carte starts without one
    int port;
    try ( ServerSocket s = new ServerSocket( 0 ) ) {
      port = s.getLocalPort();
    }
    File config = tmp.newFile( "carte.xml" );
    Files.write( config.toPath(), ( "<slave_config><slaveserver><name>w1</name><hostname>127.0.0.1</hostname><port>" + port
      + "</port><username>u</username><password>p</password><master>N</master></slaveserver></slave_config>" )
      .getBytes( StandardCharsets.UTF_8 ) );
    log = tmp.newFile( "carte.log" );
    String home = tmp.newFolder( "home" ).getAbsolutePath();
    List<String> cmd = new ArrayList<>( List.of( System.getProperty( "java.home" ) + "/bin/java", "-Xmx512m" ) );
    cmd.addAll( List.of( jvmArgs ) );
    cmd.addAll( List.of( "-DKETTLE_HOME=" + home, "-Dhelix.license.file=" + ( licence == null ? "" : licence ),
      "-DKETTLE_PLUGIN_BASE_FOLDERS=" + home, "-DKETTLE_PLUGIN_CLASSES=" + TrayCarteStartupExtensionPoint.class.getName()
        + "," + TrayCarteShutdownExtensionPoint.class.getName(),
      "-cp", System.getProperty( "surefire.test.class.path", System.getProperty( "java.class.path" ) ),
      CarteChild.class.getName(), config.getAbsolutePath(), kind, resource( file ), resource( "short.ktr" ),
      rows.toString().replaceAll( "\\.txt$", "" ) ) );
    ProcessBuilder b = new ProcessBuilder( cmd ).redirectErrorStream( true ).redirectOutput( log );
    b.environment().put( "KETTLE_HOME", home );
    b.environment().put( TrayConfig.ENV_URL, tray.url() );
    b.environment().put( TrayConfig.ENV_TOKEN, "t" );
    b.environment().put( TrayConfig.ENV_WORKER_ID, "w1" );
    b.environment().put( TrayConfig.ENV_WORKER_SECRET, "worker-secret-0123456789" );
    if ( waitSeconds != null ) {
      b.environment().put( TrayConfig.ENV_SHUTDOWN_WAIT_SECONDS, waitSeconds );
    }
    carte = b.start();
    assertTrue( log(), StubTray.await( () -> !carte.isAlive() || log().contains( "CHILD run started" ), 90_000 ) );
    assertTrue( log(), carte.isAlive() );
    Thread.sleep( 500 );
  }

  private String log() {
    try {
      return new String( Files.readAllBytes( log.toPath() ), StandardCharsets.UTF_8 );
    } catch ( java.io.IOException e ) {
      return e.toString();
    }
  }

  private int rows() throws Exception {
    return Files.exists( rows ) ? Files.readAllLines( rows ).size() : 0;
  }

  /** SIGTERM, as `docker stop` and Kubernetes send it. */
  private void sigterm() {
    carte.destroy();
  }

  private long exited( int withinSeconds ) throws Exception {
    long start = System.nanoTime();
    assertTrue( log(), carte.waitFor( withinSeconds, TimeUnit.SECONDS ) );
    assertEquals( log(), 143, carte.exitValue() ); // as Java exits on SIGTERM
    return TimeUnit.NANOSECONDS.toSeconds( System.nanoTime() - start );
  }

  private String lastStatusBeforeDeregistering() {
    String status = null;
    for ( StubTray.Request r : tray.requests ) {
      if ( r.method.equals( "DELETE" ) ) {
        return status;
      }
      if ( r.path.endsWith( "/heartbeat" ) ) {
        for ( com.fasterxml.jackson.databind.JsonNode run : r.body.path( "runs" ) ) {
          status = run.path( "status" ).asText();
        }
      }
    }
    return "never deregistered";
  }

  @Test
  public void aJobThatOpensFilesAfterTheSignalFinishesAndTrayHearsOfIt() throws Exception {
    start( "60", "job", "later-files.kjb" );
    assertTrue( log(), log().contains( "first finishes its running work, for up to 60 s" ) );
    sigterm();
    Thread.sleep( 1000 );
    sigterm(); // a second one neither shortens nor restarts the wait
    long took = exited( 40 );
    assertTrue( took + " s", took < 25 );
    assertEquals( log(), 3, rows() );
    assertEquals( log(), "Finished", lastStatusBeforeDeregistering() );
    assertEquals( 1, tray.count( "POST", "/workers/w1/drain" ) );
  }

  /** What happens without the wait; it also shows that the job above really depends on it. */
  @Test
  public void withoutTheSettingCarteStopsAtOnceAsBefore() throws Exception {
    start( null, "job", "later-files.kjb" );
    sigterm();
    exited( 30 );
    assertEquals( 0, rows() );
    assertEquals( 0, tray.count( "POST", "/workers/w1/drain" ) );
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
  }

  @Test
  public void aRunThatNeverEndsIsCutOffAtTheLimit() throws Exception {
    start( "3", "trans", "endless.ktr" );
    sigterm();
    long took = exited( 30 );
    assertTrue( took + " s", took >= 2 && took < 15 );
    assertTrue( log(), log().contains( "Cut off: trans 'endless'" ) );
    assertEquals( log(), "Running", lastStatusBeforeDeregistering() );
  }

  @Test
  public void theJobFinishesWhenTrayIsGoneAndCarteStopsWithinTheLimit() throws Exception {
    start( "14", "job", "later-files.kjb" );
    tray.close();
    sigterm();
    long took = exited( 40 );
    assertTrue( took + " s", took < 30 );
    assertEquals( log(), 3, rows() );
  }

  @Test
  public void whenJavaKeepsSigtermToItselfCarteSaysSoAndRuns() throws Exception {
    start( "60", "job", "later-files.kjb", "-Xrs" );
    assertTrue( log(), log().contains( "this Java doesn't let Carte handle SIGTERM" ) );
    assertFalse( log().contains( "first finishes its running work" ) );
    assertTrue( log(), StubTray.await( () -> {
      try {
        return rows() == 3;
      } catch ( Exception e ) {
        return false;
      }
    }, 30_000 ) );
  }
}
