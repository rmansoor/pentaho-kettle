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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointPluginType;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.job.Job;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.SlaveServerConfig;
import org.pentaho.di.www.TransformationMap;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Server runs with the real engine, from packages made here. */
public class ServerRunTest {

  @ClassRule
  public static TemporaryFolder tmp = new TemporaryFolder();

  private static final String RUN = "8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f";
  private static final String SECRET = "pa$$w&rd-for-tests";
  private static final String TOKEN = "run-token-for-tests-only";
  private static final String WORKER_SETTING = "WORKER_DB_PASSWORD";
  private static String oldHome;

  private TransformationMap transformations;
  private JobMap jobs;
  private ServerRunPackage next;

  @BeforeClass
  public static void kettle() throws Exception {
    // Kettle prefers the environment variable, and then these tests would read and write somebody's own files.
    assertNull( "unset the environment variable KETTLE_HOME for these tests", System.getenv( "KETTLE_HOME" ) );
    oldHome = System.getProperty( "KETTLE_HOME" );
    Path home = tmp.newFolder( "home" ).toPath();
    Files.createDirectories( home.resolve( ".kettle" ) );
    Files.writeString( home.resolve( ".kettle/kettle.properties" ), WORKER_SETTING + "=of-the-worker\n" );
    // A shared connection of this worker with the name a pipeline uses.
    Files.writeString( home.resolve( ".kettle/shared.xml" ), "<sharedobjects>" + connection( "Warehouse", "worker-own" )
      + connection( "OnlyHere", "worker-own" ) + "</sharedobjects>" );
    System.setProperty( "KETTLE_HOME", home.toString() );
    KettleEnvironment.init( false );
    for ( Class<?> c : new Class<?>[] { TrayServerRunTransExtensionPoint.class, TrayServerRunJobExtensionPoint.class } ) {
      ExtensionPoint a = c.getAnnotation( ExtensionPoint.class );
      ExtensionPointPluginType.getInstance().registerCustom( c, "x", a.id(), a.extensionPointId(), a.description(), null );
    }
    org.pentaho.di.core.extension.ExtensionPointMap.getInstance().reInitialize();
    RunMasks.install();
  }

  @AfterClass
  public static void back() {
    KettleLogStore.getAppender().setFilter( null );
    if ( oldHome == null ) {
      System.clearProperty( "KETTLE_HOME" );
    } else {
      System.setProperty( "KETTLE_HOME", oldHome );
    }
  }

  @Before
  public void setUp() {
    transformations = new TransformationMap();
    transformations.setSlaveServerConfig( new SlaveServerConfig() );
    jobs = new JobMap();
    jobs.setSlaveServerConfig( new SlaveServerConfig() );
  }

  private static String connection( String name, String host ) {
    return "<connection><name>" + name + "</name><server>" + host + "</server><type>GENERIC</type><access>Native</access>"
      + "<database>d</database><port>1</port><username>u</username><password>" + SECRET.replace( "&", "&amp;" )
      + "</password></connection>";
  }

  /** One row, whose fields are the given texts with variables filled in, written to the log. */
  private static String trans( String name, String extra, String... shown ) {
    StringBuilder fields = new StringBuilder();
    StringBuilder names = new StringBuilder();
    for ( int i = 0; i < shown.length; i++ ) {
      fields.append( "<field><name>f" ).append( i ).append( "</name><variable>" ).append( shown[ i ] )
        .append( "</variable><type>String</type><length>-1</length><precision>-1</precision><trim_type>none</trim_type></field>" );
      names.append( "<field><name>f" ).append( i ).append( "</name></field>" );
    }
    return "<transformation><info><name>" + name + "</name><parameters><parameter><name>DAY</name><default_value>none"
      + "</default_value><description/></parameter></parameters></info>" + extra
      + "<order><hop><from>rows</from><to>vars</to><enabled>Y</enabled></hop><hop><from>vars</from><to>log</to>"
      + "<enabled>Y</enabled></hop></order>"
      + "<step><name>rows</name><type>RowGenerator</type><copies>1</copies><fields/><limit>1</limit>"
      + "<never_ending>N</never_ending></step>"
      + "<step><name>vars</name><type>GetVariable</type><copies>1</copies><fields>" + fields + "</fields></step>"
      + "<step><name>log</name><type>WriteToLog</type><copies>1</copies><loglevel>log_level_basic</loglevel>"
      + "<displayHeader>Y</displayHeader><limitRows>N</limitRows><limitRowsNumber>0</limitRowsNumber><logmessage/><fields>"
      + names + "</fields></step></transformation>";
  }

  private static String entry( String name, String type, String more, int x ) {
    return "<entry><name>" + name + "</name><description/><type>" + type + "</type>" + more
      + "<parallel>N</parallel><draw>Y</draw><nr>0</nr><xloc>" + x + "</xloc><yloc>50</yloc></entry>";
  }

  private static String job( String call ) {
    return "<job><name>main</name><directory>/</directory><entries>"
      + entry( "START", "SPECIAL", "<start>Y</start><dummy>N</dummy><repeat>N</repeat>", 50 )
      + entry( "call", "TRANS", call + "<parameters><pass_all_parameters>Y</pass_all_parameters></parameters>"
        + "<wait_until_finished>Y</wait_until_finished>", 150 )
      + "</entries><hops><hop><from>START</from><to>call</to><from_nr>0</from_nr><to_nr>0</to_nr><enabled>Y</enabled>"
      + "<evaluation>Y</evaluation><unconditional>Y</unconditional></hop></hops></job>";
  }

  private static ServerRunPackage pack( String kind, String main, Map<String, String> pipelines, Map<String, Object> more )
    throws Exception {
    Map<String, Object> p = new HashMap<>( Map.of( "version", 1, "runId", RUN, "attempt", 1, "workerId", "w1",
      "token", TOKEN, "server", "https://s/pentaho", "kind", kind, "main", main, "pipelines", pipelines ) );
    p.put( "connections", List.of( connection( "Warehouse", "from-the-server" ) ) );
    p.put( "mask", List.of( SECRET ) );
    p.putAll( more );
    ObjectMapper json = new ObjectMapper();
    return json.readValue( json.writeValueAsBytes( p ), ServerRunPackage.class );
  }

  private TrayRunServlet.Started start() throws Exception {
    TrayRunRequest r = TrayRunRequest.parse( new ObjectMapper().readTree( "{\"trayJobId\":\"6f1c2d7e-0001-4a1b-8c2d-"
      + "000000000001\",\"kind\":\"" + ( "job".equals( next.kind() ) ? "job" : "trans" ) + "\",\"source\":{\"type\":\"server\"},"
      + "\"runId\":\"" + RUN + "\",\"attempt\":1,\"serverUrl\":\"https://s/pentaho\"}" ) );
    return new KettleRunStarter( transformations, jobs, null, ( a, b ) -> null, x -> next ).start( r );
  }

  private Trans runTrans() throws Exception {
    Trans t = transformations.getTransformation( entryOf( start() ) );
    t.waitUntilFinished();
    waitFor( t::isFinished );
    return t;
  }

  private org.pentaho.di.www.CarteObjectEntry entryOf( TrayRunServlet.Started s ) {
    return new org.pentaho.di.www.CarteObjectEntry( s.name, s.carteId );
  }

  private Job runJob() throws Exception {
    Job j = jobs.getJob( entryOf( start() ) );
    j.waitUntilFinished( 60_000 );
    waitFor( j::isFinished );
    return j;
  }

  private static void waitFor( java.util.function.BooleanSupplier done ) throws InterruptedException {
    long end = System.currentTimeMillis() + 30_000;
    while ( !done.getAsBoolean() ) {
      assertTrue( "timed out", System.currentTimeMillis() < end );
      Thread.sleep( 20 );
    }
  }

  private static String log( String channel ) {
    return KettleLogStore.getAppender().getBuffer( channel, false ).toString();
  }

  private static void assertNoTempFolders() throws Exception {
    Path runs = ServerRunFiles.inKettleHome( "w1" );
    waitFor( () -> {
      try ( var left = Files.list( runs ) ) {
        return left.findAny().isEmpty();
      } catch ( java.io.IOException e ) {
        return false;
      }
    } );
  }

  @Test
  public void aTransformationRunsWithThePackagesValuesAndNotTheWorkers() throws Exception {
    next = pack( "transformation", "/home/suzy/load.ktr", Map.of( "/home/suzy/load.ktr",
      trans( "load", "", "day=${DAY}", "region=${REGION}", "worker=[${" + WORKER_SETTING + "}]", "home=[${user.home}]",
        "dir=${Internal.Entry.Current.Directory}", "tmp=${java.io.tmpdir}" ) ),
      Map.of( "parameters", Map.of( "DAY", "2026-12-17" ), "variables", Map.of( "REGION", "eu" ) ) );
    assertEquals( "of-the-worker", System.getProperty( WORKER_SETTING ) );
    Trans t = runTrans();
    String log = log( t.getLogChannelId() );
    assertEquals( log, 0, t.getErrors() );
    assertTrue( log, log.contains( "day=2026-12-17" ) );
    assertTrue( log, log.contains( "region=eu" ) );
    assertTrue( log, log.contains( "worker=[]" ) );
    assertTrue( log, log.contains( "home=[]" ) );
    assertTrue( log, log.contains( "dir=/home/suzy" ) );
    assertTrue( log, log.contains( "tmp=" + ServerRunFiles.inKettleHome( "w1" ) ) );
    assertNoTempFolders();
  }

  @Test
  public void passwordsAndTheTokenNeverReachTheLog() throws Exception {
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr",
      trans( "load", "", "a=${A}", "b=${B}", "c=${C}", "d=${D}" ) ),
      Map.of( "variables", Map.of( "A", "x" + SECRET + "y", "B", java.net.URLEncoder.encode( SECRET, "UTF-8" ),
        "C", org.pentaho.di.core.encryption.Encr.encryptPassword( SECRET ), "D", TOKEN ) ) );
    StringBuilder listener = new StringBuilder();
    org.pentaho.di.core.logging.KettleLoggingEventListener l = e -> {
      synchronized ( listener ) {
        listener.append( e.getMessage() ).append( '\n' );
      }
    };
    KettleLogStore.getAppender().addLoggingEventListener( l );
    Trans t = runTrans();
    KettleLogStore.getAppender().removeLoggingEventListener( l );
    String log = log( t.getLogChannelId() );
    assertTrue( log, log.contains( "a=x***y" ) );
    for ( String text : new String[] { log, listener.toString() } ) {
      for ( String secret : new String[] { SECRET, TOKEN, java.net.URLEncoder.encode( SECRET, "UTF-8" ),
        org.pentaho.di.core.encryption.Encr.encryptPassword( SECRET ) } ) {
        assertFalse( text.contains( secret ) );
      }
    }
  }

  @Test
  public void connectionsComeOnlyFromThePackage() throws Exception {
    ServerRunPackage p = pack( "transformation", "/load.ktr", Map.of( "/load.ktr",
      trans( "load", connection( "Warehouse", "from-the-file" ) + connection( "InFile", "from-the-file" ), "x" ) ), Map.of() );
    TransMeta meta = (TransMeta) ServerRunRepository.main( ServerRunRepository.of( p, tmp.newFolder().toPath() ) );
    assertEquals( "from-the-server", meta.findDatabase( "Warehouse" ).getHostname() );
    assertNull( meta.findDatabase( "InFile" ) );
    assertNull( meta.findDatabase( "OnlyHere" ) );
    assertEquals( 1, meta.getDatabases().size() );
    // This worker's own pipelines do see its shared connections, so the test above means something.
    TransMeta own = new TransMeta();
    own.loadXML( org.pentaho.di.core.xml.XMLHandler.loadXMLString( trans( "own", "", "x" ) ).getDocumentElement(), null, true );
    assertNotNull( own.findDatabase( "OnlyHere" ) );
  }

  @Test
  public void aJobRunsATransformationOfThePackage() throws Exception {
    for ( String call : new String[] {
      "<specification_method>rep_name</specification_method><transname>load</transname><directory>/home/suzy</directory>",
      "<specification_method>rep_name</specification_method><transname>load</transname>"
        + "<directory>${Internal.Entry.Current.Directory}</directory>",
      "<specification_method>filename</specification_method><filename>/home/suzy/load.ktr</filename>" } ) {
      next = pack( "job", "/home/suzy/main.kjb", Map.of( "/home/suzy/main.kjb", job( call ), "/home/suzy/load.ktr",
        trans( "load", "", "day=${DAY}", "worker=[${" + WORKER_SETTING + "}]", "region=${REGION}" ) ),
        Map.of( "parameters", Map.of( "DAY", "2026-12-17" ), "variables", Map.of( "REGION", "eu" ) ) );
      Job j = runJob();
      String log = log( j.getLogChannelId() );
      assertEquals( log, 0, j.getErrors() );
      assertTrue( log, log.contains( "day=2026-12-17" ) );
      assertTrue( log, log.contains( "worker=[]" ) );
      assertTrue( log, log.contains( "region=eu" ) );
      assertNoTempFolders();
    }
  }

  /** Kettle gives every entry this worker's metastore just before it runs. */
  @Test
  public void entriesDontGetTheWorkersMetastore() throws Exception {
    Repository rep = ServerRunRepository.of( pack( "job", "/main.kjb", Map.of( "/main.kjb", job( "" ) ), Map.of() ),
      tmp.newFolder().toPath() );
    Job j = new Job( rep, (org.pentaho.di.job.JobMeta) ServerRunRepository.main( rep ) );
    new TrayServerRunJobExtensionPoint().callExtensionPoint( j.getLogChannel(), j );
    org.pentaho.di.job.entry.JobEntryInterface entry = org.mockito.Mockito.mock( org.pentaho.di.job.entry.JobEntryInterface.class );
    j.getJobEntryListeners().forEach( l -> l.beforeExecution( j, null, entry ) );
    org.mockito.Mockito.verify( entry ).setMetaStore( org.mockito.ArgumentMatchers.same( rep.getRepositoryMetaStore() ) );
  }

  /** Kettle would look for the file on this worker, too. */
  @Test
  public void aFileOfThisWorkerIsNeverRun() throws Exception {
    Path file = tmp.newFile( "local.ktr" ).toPath();
    Files.writeString( file, trans( "local", "", "from-the-workers-disk" ) );
    next = pack( "job", "/main.kjb", Map.of( "/main.kjb",
      job( "<specification_method>filename</specification_method><filename>" + file + "</filename>" ) ), Map.of() );
    Job j = runJob();
    String log = log( j.getLogChannelId() );
    assertTrue( log, j.getErrors() > 0 );
    assertFalse( log, log.contains( "from-the-workers-disk" ) );
    assertTrue( log, log.contains( "isn't in the package" ) );
  }

  @Test
  public void aPipelineTheServerDidntSendIsNamed() throws Exception {
    next = pack( "job", "/main.kjb", Map.of( "/main.kjb", job(
      "<specification_method>rep_name</specification_method><transname>other</transname><directory>/</directory>" ) ), Map.of() );
    Job j = runJob();
    assertTrue( j.getErrors() > 0 );
    assertTrue( log( j.getLogChannelId() ).contains( "no pipeline other" ) );
  }

  @Test
  public void theRunIsStoppedWhenItsTimeIsOver() throws Exception {
    String endless = trans( "load", "", "x" ).replace( "<never_ending>N<", "<never_ending>Y<" )
      .replace( "<limit>1</limit>", "<limit>1</limit><interval_in_ms>100</interval_in_ms><row_time_field>n</row_time_field>"
        + "<last_time_field>l</last_time_field>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", endless ), Map.of( "limits", Map.of( "runSeconds", 1 ) ) );
    Trans t = transformations.getTransformation( entryOf( start() ) );
    waitFor( () -> t.isFinishedOrStopped() && !t.isRunning() );
    assertTrue( t.isStopped() );
    assertNoTempFolders();
  }

  @Test
  public void whatDoesntStartLeavesNothingBehind() throws Exception {
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", "<transformation><info>" ), Map.of() );
    try {
      start();
      fail( "started" );
    } catch ( KettleException e ) {
      assertNotNull( e.getMessage() );
    }
    assertNoTempFolders();
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ),
      Map.of( "preview", Map.of( "step", "log", "rows", 10 ) ) );
    try {
      start();
      fail( "started" );
    } catch ( ServerRunPackage.Refused e ) {
      assertTrue( e.getMessage().contains( "previews" ) );
    }
    assertNoTempFolders();
  }

  @Test
  public void theRepositoryCantBeWrittenTo() throws Exception {
    Repository rep = ServerRunRepository.of( pack( "transformation", "/load.ktr",
      Map.of( "/load.ktr", trans( "load", "", "x" ) ), Map.of() ), tmp.newFolder().toPath() );
    for ( java.util.concurrent.Callable<?> write : List.<java.util.concurrent.Callable<?>>of(
      () -> {
        rep.save( new TransMeta(), "x", null );
        return null;
      },
      () -> {
        rep.deleteTransformation( null );
        return null;
      },
      () -> rep.createRepositoryDirectory( rep.findDirectory( "/" ), "x" ) ) ) {
      try {
        write.call();
        fail( "written" );
      } catch ( KettleException e ) {
        assertTrue( e.getMessage().contains( "only its own pipelines" ) );
      }
    }
  }

  /** A line that can't be checked is replaced, and whatever was logging goes on. */
  @Test
  public void theFilterFailsClosed() throws Exception {
    RunMasks.add( "t", List.of( SECRET ) );
    try {
      for ( int part = 0; part < 2; part++ ) {
        boolean channelFails = part == 1;
        org.pentaho.di.core.logging.KettleLoggingEvent e = RunMasks.filter( new org.pentaho.di.core.logging.KettleLoggingEvent(
          new org.pentaho.di.core.logging.LogMessage( SECRET, "channel", org.pentaho.di.core.logging.LogLevel.ERROR ) {
            @Override
            public String getMessage() {
              throw new IllegalStateException( SECRET );
            }

            @Override
            public String getLogChannelId() {
              if ( channelFails ) {
                throw new StackOverflowError();
              }
              return "channel";
            }
          }, 0L, org.pentaho.di.core.logging.LogLevel.ERROR ) );
        assertFalse( e.getMessage().toString().contains( SECRET ) );
        assertTrue( e.getMessage().toString().contains( "left out" ) );
      }
    } finally {
      RunMasks.remove( "t" );
    }
  }

  @Test
  public void withoutItsOwnLogFilterAServerRunIsRefused() throws Exception {
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ), Map.of() );
    KettleLogStore.getAppender().setFilter( e -> e );
    try {
      start();
      fail( "started" );
    } catch ( ServerRunPackage.Refused e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "replaced the log filter" ) );
    } finally {
      RunMasks.install();
    }
    assertTrue( transformations.getTransformationObjects().isEmpty() );
  }

  @Test
  public void aStopThatHangsDoesntKeepOthersFromBeingStopped() throws Exception {
    ServerRunPackage p = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ),
      Map.of( "limits", Map.of( "runSeconds", 1 ) ) );
    Path runs = tmp.newFolder().toPath();
    org.pentaho.di.core.logging.LogChannel log = new org.pentaho.di.core.logging.LogChannel( "t" );
    java.util.concurrent.CountDownLatch hanging = new java.util.concurrent.CountDownLatch( 1 );
    java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch( 1 );
    java.util.concurrent.CountDownLatch second = new java.util.concurrent.CountDownLatch( 1 );
    ServerRun one = ServerRun.prepare( p, runs, log );
    ServerRun two = ServerRun.prepare( p, runs, log );
    try {
      one.started( () -> {
        hanging.countDown();
        try {
          release.await();
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
        }
      } );
      assertTrue( hanging.await( 20, java.util.concurrent.TimeUnit.SECONDS ) );
      two.started( second::countDown );
      assertTrue( "the second run is stopped while the first one's stop hangs",
        second.await( 20, java.util.concurrent.TimeUnit.SECONDS ) );
    } finally {
      release.countDown();
      one.ended();
      two.ended();
    }
  }

  @Test
  public void eachWorkerClearsOnlyItsOwnLeftovers() throws Exception {
    Path runs = tmp.newFolder().toPath();
    Path outside = tmp.newFile( "precious.txt" ).toPath();
    Path mine = runs.resolve( ServerRunFiles.fileName( "a" ) );
    Path others = runs.resolve( ServerRunFiles.fileName( "b" ) );
    Files.createSymbolicLink( ServerRunFiles.create( mine, RUN, 1 ).resolve( "link" ), outside.getParent() );
    Path kept = ServerRunFiles.create( others, RUN, 1 );
    org.pentaho.di.core.logging.LogChannel log = new org.pentaho.di.core.logging.LogChannel( "t" );
    ServerRunFiles.clear( mine, log );
    assertFalse( Files.exists( mine ) );
    assertTrue( Files.exists( kept ) );
    assertTrue( Files.exists( outside ) );
    // The folder itself may be a link: the link goes, not what it names.
    Files.createSymbolicLink( mine, kept );
    ServerRunFiles.clear( mine, log );
    assertFalse( Files.exists( mine, java.nio.file.LinkOption.NOFOLLOW_LINKS ) );
    assertTrue( Files.exists( kept ) );
  }

  @Test
  public void aWorkerIdMakesASafeAndUniqueFileName() {
    for ( String id : new String[] { "../../etc", "a/b", "..", ".", "x".repeat( 300 ), "a b:c\\d" } ) {
      assertTrue( id, ServerRunFiles.fileName( id ).matches( "[A-Za-z0-9_-]{1,80}" ) );
    }
    assertFalse( ServerRunFiles.fileName( "a/b" ).equals( ServerRunFiles.fileName( "a_b" ) ) );
  }

  @Test
  public void linksInTheTemporaryFolderArentFollowed() throws Exception {
    Path outside = tmp.newFile( "keep.txt" ).toPath();
    Path folder = ServerRunFiles.create( tmp.getRoot().toPath().resolve( "runs" ), RUN, 1 );
    Files.createDirectories( folder.resolve( "a/b" ) );
    Files.writeString( folder.resolve( "a/b/c" ), "x" );
    Files.createSymbolicLink( folder.resolve( "link" ), outside.getParent() );
    ServerRunFiles.delete( folder );
    assertFalse( Files.exists( folder ) );
    assertTrue( Files.exists( outside ) );
  }
}
