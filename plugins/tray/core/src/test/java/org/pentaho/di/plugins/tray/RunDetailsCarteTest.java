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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.www.Carte;

/**
 * trayDetails on a real Carte (CWDI-247), for a job that somebody else sent it, not Tray: its sub-runs can be followed
 * while they run, and their last figures stay until Carte drops the run.
 */
public class RunDetailsCarteTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayDetails/";

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private StubTray tray;
  private Process carte;
  private File log;
  private int port;

  @Before
  public void startCarte() throws Exception {
    File licence = SigtermCarteTest.testLicence();
    // no test licence (a build without a licence check, CWDI-547): Carte starts without one
    tray = new StubTray();
    // Often, because ended runs are dropped with a heartbeat.
    tray.onRegister = r -> new StubTray.Reply( 200, "{\"workerId\":\"w1\",\"workerState\":\"ONLINE\",\"leaseSeconds\":60,"
      + "\"heartbeatSeconds\":1}" );
    tray.onHeartbeat = r -> new StubTray.Reply( 200, "{\"workerState\":\"ONLINE\",\"desiredState\":\"ONLINE\","
      + "\"leaseSeconds\":60,\"heartbeatSeconds\":1,\"acceptedSeq\":" + r.body.path( "seq" ).asLong() + "}" );
    try ( ServerSocket s = new ServerSocket( 0 ) ) {
      port = s.getLocalPort();
    }
    File config = tmp.newFile( "carte.xml" );
    Files.writeString( config.toPath(), "<slave_config><slaveserver><name>w1</name><hostname>127.0.0.1</hostname><port>"
      + port + "</port><username>u</username><password>p</password><master>N</master></slaveserver></slave_config>" );
    String home = tmp.newFolder( "home" ).getAbsolutePath();
    log = tmp.newFile( "carte.log" );
    ProcessBuilder b = new ProcessBuilder( List.of( System.getProperty( "java.home" ) + "/bin/java", "-Xmx512m",
      "-DKETTLE_HOME=" + home, "-Dhelix.license.file=" + ( licence == null ? "" : licence ), "-DKETTLE_PLUGIN_BASE_FOLDERS=" + home,
      "-DKETTLE_PLUGIN_CLASSES=" + TrayCarteStartupExtensionPoint.class.getName() + ","
        + TrayJobStartExtensionPoint.class.getName() + "," + TrayDetailsServlet.class.getName() + ","
        + TrayControlServlet.class.getName(),
      "-cp", System.getProperty( "surefire.test.class.path", System.getProperty( "java.class.path" ) ),
      Carte.class.getName(), config.getAbsolutePath() ) ).redirectErrorStream( true ).redirectOutput( log );
    b.environment().put( "KETTLE_HOME", home );
    b.environment().put( TrayConfig.ENV_URL, tray.url() );
    b.environment().put( TrayConfig.ENV_TOKEN, "t" );
    b.environment().put( TrayConfig.ENV_WORKER_ID, "w1" );
    b.environment().put( TrayConfig.ENV_WORKER_SECRET, SECRET );
    b.environment().put( TrayConfig.ENV_LOG_ALLOW_HTTP, "Y" );
    carte = b.start();
    assertTrue( log(), StubTray.await( () -> !carte.isAlive() || !tray.heartbeats().isEmpty(), 90_000 ) );
    assertTrue( "Carte stopped: " + log(), carte.isAlive() );
  }

  @After
  public void stopCarte() throws Exception {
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
    return new File( RunDetailsCarteTest.class.getResource( "/subruns/" + name ).toURI() ).getAbsolutePath();
  }

  private HttpResponse<String> send( String path, String body, String header, String value ) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder( URI.create( "http://127.0.0.1:" + port + path ) )
      .header( "Content-Type", "text/xml; charset=UTF-8" );
    if ( header != null ) {
      b.header( header, value );
    }
    return HttpClient.newHttpClient().send( ( body == null ? b.GET()
      : b.POST( HttpRequest.BodyPublishers.ofString( body ) ) ).build(), HttpResponse.BodyHandlers.ofString() );
  }

  /** As anybody with a Carte login. */
  private String login( String path, String body ) throws Exception {
    return send( path, body, "Authorization",
      "Basic " + Base64.getEncoder().encodeToString( "u:p".getBytes( StandardCharsets.UTF_8 ) ) ).body();
  }

  /** As Tray. */
  private HttpResponse<String> details( String body ) throws Exception {
    return signed( PATH, body );
  }

  private String control( String kind, String id, String action ) throws Exception {
    HttpResponse<String> r = signed( TrayControlServlet.CONTEXT_PATH + "/",
      "{\"kind\":\"" + kind + "\",\"carteId\":\"" + id + "\",\"action\":\"" + action + "\"}" );
    return r.statusCode() + " " + r.body();
  }

  private HttpResponse<String> signed( String path, String body ) throws Exception {
    return send( path, body, TraySignature.HEADER, TraySignature.sign( TraySignature.key( SECRET ), "POST", path,
      System.currentTimeMillis() / 1000, UUID.randomUUID().toString(), body.getBytes( StandardCharsets.UTF_8 ) ) );
  }

  private JsonNode at( String id, String path ) throws Exception {
    HttpResponse<String> r = details( "{\"kind\":\"job\",\"carteId\":\"" + id + "\",\"path\":[" + path + "]}" );
    JsonNode a = JSON.readTree( r.body() );
    return r.statusCode() == 200 ? a : null;
  }

  private interface Check {
    boolean holds() throws Exception;
  }

  /** Waits, and says what Carte knew and logged at the end, not at the start. */
  private void await( String id, String path, Check check ) throws Exception {
    boolean ok = StubTray.await( () -> {
      try {
        return check.holds();
      } catch ( Exception e ) {
        return false;
      }
    }, 30_000 );
    if ( !ok ) {
      throw new AssertionError( path + " -> " + at( id, path ) + "\nin " + at( id, "" ) + "\n" + log() );
    }
  }

  private static String part( String name, int copy ) {
    return "{\"name\":\"" + name + "\",\"copy\":" + copy + "}";
  }

  private static String entries( JsonNode job ) {
    List<String> out = new ArrayList<>();
    job.path( "entries" ).forEach( e -> out.add( e.path( "name" ).asText() + "." + e.path( "copy" ).asInt() + "#"
      + e.path( "execution" ).asInt() + " " + e.path( "state" ).asText() ) );
    return String.join( ", ", out );
  }

  private static JsonNode step( JsonNode trans, String name ) {
    for ( JsonNode s : trans.path( "steps" ) ) {
      if ( name.equals( s.path( "name" ).asText() ) ) {
        return s;
      }
    }
    return null;
  }

  @Test
  public void subRunsOfAJobTrayDidNotStartCanBeFollowed() throws Exception {
    String job = Files.readString( new File( resource( "outer.kjb" ) ).toPath() ).replaceFirst( "(?s)^.*?<job>", "<job>" );
    String added = login( "/kettle/addJob/?xml=Y", "<job_configuration>" + job + "<job_execution_configuration><variables>"
      + "<variable><name>KTR</name><value>" + resource( "inner.ktr" ) + "</value></variable><variable><name>SUB_JOB</name>"
      + "<value>" + resource( "nested.kjb" ) + "</value></variable><variable><name>CUSTOMER</name><value>variable-canary"
      + "</value></variable></variables><log_level>Basic</log_level></job_execution_configuration></job_configuration>" );
    Matcher m = Pattern.compile( "<id>([^<]+)</id>" ).matcher( added );
    assertTrue( added, m.find() );
    String id = m.group( 1 );
    JsonNode before = at( id, "" );
    assertEquals( "waiting", before.path( "state" ).asText() );
    assertEquals( 4, before.path( "layout" ).path( "nodes" ).size() );
    String started = login( "/kettle/startJob/?xml=Y&name=outer&id=" + id, null );
    assertTrue( started + log(), started.contains( "OK" ) );

    // Each place, while it runs: two copies of one entry, and a transformation two levels down.
    for ( String path : List.of( part( "Load", 0 ), part( "Load", 1 ), part( "Nested", 0 ) + "," + part( "Inner", 0 ) ) ) {
      JsonNode[] seen = new JsonNode[ 1 ];
      long[] loading = new long[ 1 ];
      await( id, path, () -> {
        JsonNode a = at( id, path );
        JsonNode slow = a == null ? null : step( a, "slow" );
        if ( a != null && slow == null ) { // Kettle is still loading it: known to run, with nothing to show yet
          assertTrue( a.toString(), List.of( "running", "waiting" ).contains( a.path( "state" ).asText() ) );
          loading[ 0 ] = loading[ 0 ] == 0 ? System.nanoTime() : loading[ 0 ];
        } else if ( slow != null && loading[ 0 ] > 0 ) {
          System.out.println( "FIGURES " + path + " came "
            + TimeUnit.NANOSECONDS.toMillis( System.nanoTime() - loading[ 0 ] ) + " ms after its entry began" );
          loading[ 0 ] = -1;
        }
        long written = slow == null ? 0 : slow.path( "written" ).asLong();
        seen[ 0 ] = written > 0 && written < 4 ? a : null;
        return seen[ 0 ] != null;
      } );
      assertEquals( "trans", seen[ 0 ].path( "kind" ).asText() );
      assertEquals( "running", seen[ 0 ].path( "state" ).asText() );
      assertEquals( "running", step( seen[ 0 ], "slow" ).path( "state" ).asText() );
      assertEquals( 1, seen[ 0 ].path( "execution" ).path( "number" ).asInt() );
    }

    // Afterwards their last figures are still there, though Kettle has forgotten them.
    JsonNode load = at( id, part( "Load", 1 ) );
    assertNotNull( log(), load );
    assertEquals( "finished", load.path( "state" ).asText() );
    assertEquals( 4, step( load, "slow" ).path( "written" ).asLong() );
    assertEquals( 4, step( load, "gen" ).path( "written" ).asLong() );

    // The layout: what is needed to draw it, sent once, with no setting or variable in it.
    JsonNode layout = load.path( "layout" );
    assertEquals( "{\"name\":\"slow\",\"copy\":0,\"type\":\"UserDefinedJavaClass\",\"category\":" + layout.at( "/nodes/1/category" )
      + ",\"missing\":false,\"x\":176,\"y\":72,\"copies\":2}", layout.at( "/nodes/1" ).toString() );
    assertEquals( "{\"from\":\"gen\",\"fromCopy\":0,\"to\":\"slow\",\"toCopy\":0,\"kind\":\"normal\",\"enabled\":true}",
      layout.at( "/hops/0" ).toString() );
    assertEquals( "{\"text\":\"Runs at six for ${CUSTOMER}\",\"x\":40,\"y\":200,\"width\":180,\"height\":40}",
      layout.at( "/notes/0" ).toString() );
    assertFalse( load.toString(), load.toString().contains( "canary" ) || load.toString().contains( ".ktr" ) );
    String again = details( "{\"kind\":\"job\",\"carteId\":\"" + id + "\",\"path\":[" + part( "Load", 1 )
      + "],\"layoutId\":" + load.path( "layoutId" ) + "}" ).body();
    assertFalse( again, again.contains( "\"layout\":" ) );
    assertEquals( load.path( "steps" ), JSON.readTree( again ).path( "steps" ) );

    // Round the loop: an entry shows its latest execution.
    await( id, part( "Load", 0 ), () -> at( id, part( "Load", 0 ) ).path( "execution" ).path( "number" ).asInt() == 2 );
    assertEquals( "START.0#1 finished, Load.1#1 finished, Nested.0#1 finished, Load.0#2 running", entries( at( id, "" ) ) );
    assertEquals( "START.0#1 finished, Inner.0#1 finished", entries( at( id, part( "Nested", 0 ) ) ) );
    assertEquals( 404, details( "{\"kind\":\"job\",\"carteId\":\"" + id + "\",\"path\":[" + part( "Other", 0 ) + "]}" )
      .statusCode() );

    // Tray stops it: at once "stopping", and "stopped" only when it has ended.
    assertEquals( "200 {\"applied\":true,\"state\":\"stopping\"}", control( "job", id, "stop" ) );
    await( id, "", () -> "stopped".equals( at( id, "" ).path( "state" ).asText() ) );
    assertTrue( entries( at( id, "" ) ), entries( at( id, "" ) ).contains( "Load.0#2 stopped" ) );

    // A Carte login isn't Tray's signature, and once Carte drops the run nobody gets anything.
    assertFalse( login( PATH, "{\"kind\":\"job\",\"carteId\":\"" + id + "\"}" ).contains( "layout" ) );
    login( "/kettle/removeJob/?xml=Y&name=outer&id=" + id, null );
    HttpResponse<String> gone = details( "{\"kind\":\"job\",\"carteId\":\"" + id + "\"}" );
    assertEquals( gone.body(), 404, gone.statusCode() );
  }

  @Test
  public void aTransformationCanBePausedResumedAndStopped() throws Exception {
    String trans = Files.readString( new File( resource( "inner.ktr" ) ).toPath() )
      .replaceFirst( "(?s)^.*?<transformation>", "<transformation>" ).replaceAll( "<limit>\\d+</limit>", "<limit>1000</limit>" );
    String added = login( "/kettle/addTrans/?xml=Y", "<transformation_configuration>" + trans
      + "<transformation_execution_configuration><log_level>Basic</log_level></transformation_execution_configuration>"
      + "</transformation_configuration>" );
    Matcher m = Pattern.compile( "<id>([^<]+)</id>" ).matcher( added );
    assertTrue( added, m.find() );
    String id = m.group( 1 );
    assertEquals( "200 {\"applied\":false,\"state\":\"waiting\"}", control( "trans", id, "stop" ) );
    String name = Pattern.compile( "<name>([^<]+)</name>" ).matcher( trans ).results().findFirst().orElseThrow().group( 1 );
    String started = login( "/kettle/startTrans/?xml=Y&name=" + name + "&id=" + id, null );
    assertTrue( started + log(), started.contains( "OK" ) );
    assertTrue( log(), StubTray.await( () -> written( id ) > 0, 30_000 ) );

    assertEquals( "200 {\"applied\":true,\"state\":\"paused\"}", control( "trans", id, "pause" ) );
    assertEquals( "200 {\"applied\":false,\"state\":\"paused\"}", control( "trans", id, "pause" ) );
    Thread.sleep( 4_000 ); // what was already between two steps
    long then = written( id );
    Thread.sleep( 4_000 );
    assertEquals( "rows written while paused", then, written( id ) );

    assertEquals( "200 {\"applied\":true,\"state\":\"running\"}", control( "trans", id, "resume" ) );
    assertTrue( log(), StubTray.await( () -> written( id ) > then, 30_000 ) );

    String stop = control( "trans", id, "stop" );
    assertTrue( stop, stop.startsWith( "200 {\"applied\":true,\"state\":\"stop" ) );
    assertTrue( log(), StubTray.await( () -> {
      try {
        return "200 {\"applied\":false,\"state\":\"stopped\"}".equals( control( "trans", id, "stop" ) );
      } catch ( Exception e ) {
        return false;
      }
    }, 30_000 ) );
  }

  private long written( String transId ) {
    try {
      JsonNode slow = step( JSON.readTree( details( "{\"kind\":\"trans\",\"carteId\":\"" + transId + "\"}" ).body() ), "slow" );
      return slow == null ? 0 : slow.path( "written" ).asLong();
    } catch ( Exception e ) {
      return 0;
    }
  }
}
