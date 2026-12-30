/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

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
  /** CWDI-391: set to start Carte with {@link StopFile#SETTING}; the tests with it also run where there's no SIGTERM. */
  private Path stopFile;

  private static boolean windows() {
    return System.getProperty( "os.name" ).toLowerCase().contains( "win" );
  }

  @Before
  public void setUp() throws Exception {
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


  private void start( String waitSeconds, String kind, String file, String... jvmArgs ) throws Exception {
    if ( stopFile == null ) {
      assumeTrue( "SIGTERM", !windows() );
    }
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
    cmd.addAll( List.of( "-DKETTLE_HOME=" + home,       "-DKETTLE_PLUGIN_BASE_FOLDERS=" + home, "-DKETTLE_PLUGIN_CLASSES=" + TrayCarteStartupExtensionPoint.class.getName()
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
    if ( stopFile != null ) {
      b.environment().put( StopFile.SETTING, stopFile.toString() );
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
    return exited( withinSeconds, 143 ); // as Java exits on SIGTERM
  }

  private long exited( int withinSeconds, int code ) throws Exception {
    long start = System.nanoTime();
    assertTrue( log(), carte.waitFor( withinSeconds, TimeUnit.SECONDS ) );
    assertEquals( log(), code, carte.exitValue() );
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

  /**
   * CWDI-391: where Carte gets no SIGTERM (Windows, where Process.destroy ends a process at once; here -Xrs keeps
   * SIGTERM from Carte), the launcher's stop file lets the running work finish as SIGTERM does, and Carte then exits
   * normally.
   */
  @Test
  public void aStopFileLetsTheJobFinishWithoutAnySignal() throws Exception {
    stopFile = tmp.getRoot().toPath().resolve( "data" ).resolve( "worker.stop" );
    Files.createDirectories( stopFile.getParent() );
    Files.write( stopFile, new byte[ 0 ] ); // left over from an earlier stop: removed, and Carte keeps running
    start( "60", "job", "later-files.kjb", "-Xrs" );
    assertTrue( log(), log().contains( "Watching " + stopFile + " for a stop request" ) );
    assertFalse( "the old stop file was removed at the start", Files.exists( stopFile ) );
    assertTrue( log(), carte.isAlive() );

    Files.write( stopFile, new byte[ 0 ] );
    long took = exited( 40, 0 );
    assertTrue( took + " s", took < 30 );
    assertTrue( log(), log().contains( "Asked to stop (worker.stop)" ) );
    assertEquals( log(), 3, rows() ); // the job opened its files after the request, and finished
    assertEquals( 1, tray.count( "POST", "/workers/w1/drain" ) );
    assertEquals( "Finished", lastStatusBeforeDeregistering() );
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
    assertFalse( Files.exists( stopFile ) );
  }

  /** On Linux and macOS the launcher sends both: whichever comes first stops Carte, once. */
  @Test
  public void aStopFileAndSigtermTogetherStopCarteOnce() throws Exception {
    assumeTrue( "SIGTERM", !windows() );
    stopFile = tmp.getRoot().toPath().resolve( "worker.stop" );
    start( "60", "job", "later-files.kjb" );
    Files.write( stopFile, new byte[ 0 ] );
    sigterm();
    assertTrue( log(), carte.waitFor( 40, TimeUnit.SECONDS ) );
    assertTrue( log(), carte.exitValue() == 0 || carte.exitValue() == 143 );
    assertEquals( log(), 3, rows() );
    assertEquals( 1, tray.count( "POST", "/workers/w1/drain" ) );
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
  }

  /** Without a wait, the stop file still stops Carte, at once. */
  @Test
  public void aStopFileWithoutTheWaitStopsAtOnce() throws Exception {
    stopFile = tmp.getRoot().toPath().resolve( "worker.stop" );
    start( null, "job", "later-files.kjb", "-Xrs" );
    Files.write( stopFile, new byte[ 0 ] );
    exited( 30, 0 );
    assertEquals( 0, rows() );
    assertEquals( 0, tray.count( "POST", "/workers/w1/drain" ) );
  }
}
