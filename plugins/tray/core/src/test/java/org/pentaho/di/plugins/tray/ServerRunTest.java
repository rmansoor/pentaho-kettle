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

  /** Every transformation whose steps start, in any way. */
  @ExtensionPoint( id = "TestStarted", extensionPointId = "TransformationStartThreads", description = "" )
  public static class Started implements org.pentaho.di.core.extension.ExtensionPointInterface {
    static final List<Trans> ALL = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Override
    public void callExtensionPoint( org.pentaho.di.core.logging.LogChannelInterface log, Object o ) {
      ALL.add( (Trans) o );
    }

    static List<Trans> named( String name ) {
      return ALL.stream().filter( t -> name.equals( t.getTransMeta().getName() ) ).toList();
    }
  }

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
    forgetSharedConnections();
    KettleEnvironment.init( false );
    // Read again: when an earlier test class started Kettle, init doesn't read this home's kettle.properties.
    org.pentaho.di.core.util.EnvUtil.environmentInit();
    org.pentaho.di.core.plugins.StepPluginType.getInstance().handlePluginAnnotation(
      org.pentaho.di.trans.steps.metainject.MetaInjectMeta.class,
      org.pentaho.di.trans.steps.metainject.MetaInjectMeta.class.getAnnotation( org.pentaho.di.core.annotations.Step.class ),
      new java.util.ArrayList<>(), false, null );
    for ( Class<?> c : new Class<?>[] { TrayServerRunTransExtensionPoint.class, TrayServerRunJobExtensionPoint.class,
      TrayServerRunEntryExtensionPoint.class, Started.class } ) {
      ExtensionPoint a = c.getAnnotation( ExtensionPoint.class );
      ExtensionPointPluginType.getInstance().registerCustom( c, "x", a.id(), a.extensionPointId(), a.description(), null );
    }
    org.pentaho.di.core.extension.ExtensionPointMap.getInstance().reInitialize();
    RunMasks.install();
  }

  @AfterClass
  public static void back() {
    KettleLogStore.getAppender().setFilter( null );
    System.clearProperty( WORKER_SETTING );
    if ( oldHome == null ) {
      System.clearProperty( "KETTLE_HOME" );
    } else {
      System.setProperty( "KETTLE_HOME", oldHome );
    }
    forgetSharedConnections();
  }

  /** Kettle keeps the first shared.xml it opened for as long as the JVM runs, and an earlier test had another home. */
  private static void forgetSharedConnections() {
    org.pentaho.di.core.bowl.DefaultBowl.getInstance().setSharedObjectsIO( null );
    org.pentaho.di.core.bowl.DefaultBowl.getInstance().clearManagers();
  }

  @Before
  public void setUp() {
    Started.ALL.clear();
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

  // ---------------------------------------------------------------- every way to call a pipeline

  private static final String[] SHOWN = { "child", "worker=[${" + WORKER_SETTING + "}]", "home=[${user.home}]",
    "tmp=${java.io.tmpdir}" };

  /** A pipeline that the given kind of step can call. */
  private static String child( String calledBy ) {
    String t = trans( "child", "", SHOWN );
    String rows = t.substring( t.indexOf( "<step><name>rows" ), t.indexOf( "<step><name>vars" ) );
    switch ( calledBy ) {
      case "Mapping":
      case "SimpleMapping":
        return t.replace( rows, "<step><name>rows</name><type>MappingInput</type><copies>1</copies><fields>"
          + "<select_unspecified>N</select_unspecified></fields></step><step><name>out</name><type>MappingOutput</type>"
          + "<copies>1</copies></step>" ).replace( "</order>", "<hop><from>log</from><to>out</to><enabled>Y</enabled></hop></order>" );
      case "SingleThreader":
        return t.replace( rows, "<step><name>rows</name><type>Injector</type><copies>1</copies><fields/></step>" );
      case "JobExecutor":
        return null;
      default:
        return t;
    }
  }

  private static final String[] STEPS =
    { "TransExecutor", "JobExecutor", "Mapping", "SimpleMapping", "SingleThreader", "MetaInject" };

  private static String byFile( String path ) {
    return "<specification_method>filename</specification_method><filename>" + path + "</filename>";
  }

  private static String byName( String path ) {
    int slash = path.lastIndexOf( '/' );
    String name = path.substring( slash + 1 );
    String folder = path.substring( 0, slash );
    return "<specification_method>rep_name</specification_method><trans_name>" + name + "</trans_name><transname>" + name
      + "</transname><job_name>" + name + "</job_name><jobname>" + name + "</jobname><directory_path>" + folder
      + "</directory_path><directory>" + folder + "</directory>";
  }

  /** One row into a step that calls a pipeline. */
  private static String caller( String step, String call, String more ) {
    return "<transformation><info><name>caller</name></info><order><hop><from>one</from><to>call</to><enabled>Y</enabled>"
      + "</hop></order><step><name>one</name><type>RowGenerator</type><copies>1</copies><fields><field><name>a</name>"
      + "<type>String</type><nullif>1</nullif><length>-1</length><precision>-1</precision></field></fields><limit>1</limit>"
      + "<never_ending>N</never_ending></step><step><name>call</name><type>" + step + "</type><copies>1</copies>" + call
      + "<group_size>1</group_size><batch_size>1</batch_size><inject_step>rows</inject_step><retrieve_step>log</retrieve_step>"
      + "<mappings>" + ( step.contains( "Mapping" ) ? "<input><mapping><main_path>Y</main_path></mapping></input><output><mapping>"
      + "<main_path>Y</main_path></mapping></output><parameters><inherit_all_vars>Y</inherit_all_vars></parameters>" : more )
      + "</mappings><parameters><inherit_all_vars>Y</inherit_all_vars><pass_all_parameters>Y</pass_all_parameters></parameters>"
      + ( step.equals( "MetaInject" ) ? "" : more ) + "</step></transformation>";
  }

  /** Runs to the end, whether Kettle gives up while preparing or later; the log and the errors of the main pipeline. */
  private String failed() throws Exception {
    String log;
    long errors;
    if ( "job".equals( next.kind() ) ) {
      Job j = runJob();
      errors = j.getErrors() + ( j.getResult() == null ? 0 : j.getResult().getNrErrors() );
      log = log( j.getLogChannelId() );
    } else {
      try {
        start();
      } catch ( KettleException e ) {
        assertNotNull( e ); // a step that calls the pipeline while it is prepared
      }
      Trans t = transformations.getTransformation( transformations.getTransformationObjects().get( 0 ) );
      waitFor( () -> t.isFinishedOrStopped() || !t.isRunning() && !t.isPreparing() );
      errors = t.getErrors() + ( t.isRunning() || !t.isFinished() ? 1 : 0 );
      log = log( t.getLogChannelId() );
      transformations.removeTransformation( transformations.getTransformationObjects().get( 0 ) );
    }
    assertTrue( log, errors > 0 );
    return log;
  }

  private void assertIsolated( String what, int times ) {
    List<Trans> started = Started.named( "child" );
    assertEquals( what, times, started.size() );
    for ( Trans t : started ) {
      String log = log( t.getLogChannelId() );
      assertTrue( what + log, log.contains( "worker=[]" ) );
      assertTrue( what + log, log.contains( "home=[]" ) );
      assertTrue( what + log, log.contains( "tmp=" + ServerRunFiles.inKettleHome( "w1" ) ) );
      assertTrue( what, t.getMetaStore() instanceof org.pentaho.metastore.stores.memory.MemoryMetaStore );
      org.junit.Assert.assertSame( what, ServerRunRepository.ownerOf( t ).metaStore(), t.getMetaStore() );
    }
  }

  @Test
  public void everyStepThatCallsAPipelineRunsThePackagesOneIsolated() throws Exception {
    for ( String step : STEPS ) {
      for ( boolean named : new boolean[] { false, true } ) {
        Started.ALL.clear();
        boolean job = step.equals( "JobExecutor" );
        String path = job ? "/home/suzy/child.kjb" : "/home/suzy/child.ktr";
        Map<String, String> files = new HashMap<>( Map.of( "/home/suzy/main.ktr",
          caller( step, named ? byName( path ) : byFile( path ), "" ), path, job ? job( byFile( "/home/suzy/inner.ktr" ) ) : child( step ) ) );
        if ( job ) {
          files.put( "/home/suzy/inner.ktr", child( "TRANS" ) );
        }
        next = pack( "transformation", "/home/suzy/main.ktr", files, Map.of() );
        Trans t = runTrans();
        assertEquals( step + log( t.getLogChannelId() ), 0, t.getErrors() );
        assertIsolated( step + ( named ? " by name " : " by file " ), 1 );
        assertNoTempFolders();
      }
    }
  }

  @Test
  public void noStepRunsAFileOfThisWorker() throws Exception {
    for ( String step : STEPS ) {
      boolean job = step.equals( "JobExecutor" );
      Path folder = tmp.newFolder().toPath();
      Path file = folder.resolve( job ? "child.kjb" : "child.ktr" );
      Files.writeString( folder.resolve( "inner.ktr" ), child( "TRANS" ) );
      Files.writeString( file, job ? job( byFile( folder.resolve( "inner.ktr" ).toString() ) ) : child( step ) );
      for ( String call : new String[] { byFile( file.toString() ), byFile( "file://" + file ), byName( file.toString() ) } ) {
        Started.ALL.clear();
        next = pack( "transformation", "/main.ktr", Map.of( "/main.ktr", caller( step, call, "" ) ), Map.of() );
        String log = failed();
        assertTrue( step + call + log, Started.named( "child" ).isEmpty() );
        assertTrue( step + call + log, log.contains( "isn't in the package" ) || step.equals( "MetaInject" ) && call.equals( byName( file.toString() ) ) );
        assertNoTempFolders();
      }
    }
  }

  private static String jobCalling( String type, String call ) {
    return job( call ).replace( "<type>TRANS</type>", "<type>" + type + "</type>" );
  }

  @Test
  public void noEntryRunsAFileOfThisWorker() throws Exception {
    Path folder = tmp.newFolder().toPath();
    Files.writeString( folder.resolve( "child.ktr" ), child( "TRANS" ) );
    Files.writeString( folder.resolve( "child.kjb" ), job( byFile( folder.resolve( "child.ktr" ).toString() ) ).replace( "<name>main", "<name>called" ) );
    for ( String type : new String[] { "TRANS", "JOB" } ) {
      String file = folder.resolve( type.equals( "JOB" ) ? "child.kjb" : "child.ktr" ).toString();
      for ( String call : new String[] { byFile( file ), byFile( "file://" + file ), byName( file ), byName( "file://" + file ) } ) {
        Started.ALL.clear();
        next = pack( "job", "/main.kjb", Map.of( "/main.kjb", jobCalling( type, call ) ), Map.of() );
        String log = failed();
        assertTrue( type + call + log, Started.ALL.isEmpty() );
        // By a plain name Kettle looks only in the repository.
        assertTrue( type + call + log, log.contains( "isn't in the package" ) || call.equals( byName( file ) ) );
        assertNoTempFolders();
      }
    }
  }

  @Test
  public void anEntryRunsAJobOfThePackageIsolated() throws Exception {
    next = pack( "job", "/main.kjb", Map.of( "/main.kjb", jobCalling( "JOB", byFile( "/a/child.kjb" ) ), "/a/child.kjb",
      job( byFile( "/a/child.ktr" ) ).replace( "<name>main", "<name>called" ), "/a/child.ktr", child( "TRANS" ) ), Map.of() );
    Job j = runJob();
    assertEquals( log( j.getLogChannelId() ), 0, j.getErrors() );
    assertIsolated( "JOB", 1 );
  }

  /** Kettle doesn't pass the repository on to everything it loads: what started it decides. */
  @Test
  public void aChildWithoutARepositoryStillBelongsToTheRun() throws Exception {
    Repository rep = ServerRunRepository.of( pack( "transformation", "/load.ktr",
      Map.of( "/load.ktr", trans( "load", "", "x" ) ), Map.of() ), tmp.newFolder().toPath() );
    Trans parent = new Trans( (TransMeta) ServerRunRepository.main( rep ) );
    new TrayServerRunTransExtensionPoint().callExtensionPoint( parent.getLogChannel(), parent );
    org.pentaho.di.job.JobMeta noRepository = new org.pentaho.di.job.JobMeta();
    Job between = new Job( null, noRepository );
    between.setParentTrans( parent );
    Trans child = new Trans( new TransMeta() );
    child.setParentJob( between );
    refused( new TrayServerRunTransExtensionPoint(), child );
    refused( new TrayServerRunJobExtensionPoint(), between );
    Trans onlyParent = new Trans( new TransMeta() );
    onlyParent.setParentTrans( parent );
    refused( new TrayServerRunTransExtensionPoint(), onlyParent );
    // The path of a package's pipeline doesn't help without the repository it came from.
    onlyParent.getTransMeta().setObjectId( new org.pentaho.di.repository.StringObjectId( "/load.ktr" ) );
    refused( new TrayServerRunTransExtensionPoint(), onlyParent );
    // Other runs of this Carte aren't touched.
    Trans other = new Trans( new TransMeta() );
    new TrayServerRunTransExtensionPoint().callExtensionPoint( other.getLogChannel(), other );
    assertNull( ServerRunRepository.ownerOf( other ) );
  }

  private static void refused( org.pentaho.di.core.extension.ExtensionPointInterface point, Object run ) {
    try {
      point.callExtensionPoint( new org.pentaho.di.core.logging.LogChannel( "t" ), run );
      fail( "started" );
    } catch ( KettleException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "isn't in the package" ) );
    }
  }

  private static final String INJECT = "<mapping><target_step_name>vars</target_step_name><target_attribute_key>VARIABLE"
    + "</target_attribute_key><target_detail>Y</target_detail><source_field>filled " + String.join( " ", SHOWN )
    + "</source_field></mapping>";

  @Test
  public void metadataInjectionRunsTheFilledTemplateIsolated() throws Exception {
    next = pack( "transformation", "/main.ktr", Map.of( "/main.ktr", caller( "MetaInject", byFile( "/child.ktr" ), INJECT ),
      "/child.ktr", trans( "child", "", "template" ) ), Map.of() );
    Trans t = runTrans();
    assertEquals( log( t.getLogChannelId() ), 0, t.getErrors() );
    assertIsolated( "filled", 1 );
    String log = log( Started.named( "child" ).get( 0 ).getLogChannelId() );
    assertTrue( log, log.contains( "filled child" ) && !log.contains( "template" ) );
  }

  /** The filled template can be saved: not in the package's repository, and as a file it isn't the package's. */
  @Test
  public void aFilledTemplateThatWasSavedIsntRun() throws Exception {
    String save = byFile( "/child.ktr" ) + "<target_file>${java.io.tmpdir}/filled.ktr</target_file><no_execution>Y</no_execution>";
    Map<String, String> files = Map.of( "/main.kjb", job( byFile( "/fill.ktr" ) ).replace( "</entries>",
        entry( "filled", "TRANS", byFile( "${java.io.tmpdir}/filled.ktr" ), 250 ) + "</entries>" ).replace( "</hops>",
        "<hop><from>call</from><to>filled</to><from_nr>0</from_nr><to_nr>0</to_nr><enabled>Y</enabled><evaluation>Y</evaluation>"
          + "<unconditional>N</unconditional></hop></hops>" ),
      "/fill.ktr", caller( "MetaInject", save, INJECT ), "/child.ktr", child( "MetaInject" ) );
    next = pack( "job", "/main.kjb", files, Map.of() );
    String log = failed();
    assertTrue( log, log.contains( "can't use the repository" ) );
    next = pack( "job", "/main.kjb", files,
      Map.of( "variables", Map.of( "KETTLE_COMPATIBILITY_MDI_INJECTED_FILE_ALWAYS_IN_FILESYSTEM", "Y" ) ) );
    log = failed();
    assertTrue( log, log.contains( "The transformation filled isn't in the package" ) || log.contains( "The transformation child isn't in the package" ) );
    assertTrue( Started.named( "child" ).isEmpty() && Started.named( "filled" ).isEmpty() );
    assertNoTempFolders();
  }

  @Test
  public void nothingIsSentToAnotherServerOrACluster() throws Exception {
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    com.sun.net.httpserver.HttpServer other = com.sun.net.httpserver.HttpServer.create(
      new java.net.InetSocketAddress( "127.0.0.1", 0 ), 0 );
    other.createContext( "/", x -> {
      calls.incrementAndGet();
      x.sendResponseHeaders( 404, -1 );
      x.close();
    } );
    other.start();
    try {
      String servers = "<slaveservers><slaveserver><name>other</name><hostname>127.0.0.1</hostname><port>"
        + other.getAddress().getPort() + "</port><username>u</username><password>p</password><master>Y</master></slaveserver></slaveservers>";
      for ( String type : new String[] { "TRANS", "JOB" } ) {
        for ( String where : new String[] { "<slave_server_name>other</slave_server_name>", "<slave_server_name>${S}</slave_server_name>",
          "<cluster>Y</cluster>", "<run_configuration>Elsewhere</run_configuration>", "<run_configuration>${C}</run_configuration>" } ) {
          if ( type.equals( "JOB" ) && where.contains( "cluster" ) ) {
            continue; // there is no such setting
          }
          next = pack( "job", "/main.kjb", Map.of( "/main.kjb", jobCalling( type,
              byFile( type.equals( "JOB" ) ? "/child.kjb" : "/child.ktr" ) + where ).replace( "<entries>", servers + "<entries>" ),
            "/child.ktr", child( "TRANS" ), "/child.kjb",
              job( byFile( "/child.ktr" ) ).replace( "<name>main", "<name>called" ) ),
            Map.of( "variables", Map.of( "S", "other", "C", "Elsewhere" ) ) );
          String log = failed();
          assertTrue( type + where + log, log.contains( "stays on the worker" ) );
          assertTrue( type + where, Started.ALL.isEmpty() );
          assertEquals( type + where, 0, calls.get() );
          assertNoTempFolders();
        }
      }
    } finally {
      other.stop( 0 );
    }
    for ( String local : new String[] { "Pentaho local", "${C}" } ) {
      Started.ALL.clear();
      next = pack( "job", "/main.kjb", Map.of( "/main.kjb", job( byFile( "/child.ktr" ) + "<run_configuration>" + local
        + "</run_configuration>" ), "/child.ktr", child( "TRANS" ) ), Map.of( "variables", Map.of( "C", "Pentaho local" ) ) );
      Job j = runJob();
      assertEquals( log( j.getLogChannelId() ), 0, j.getErrors() );
      assertIsolated( local, 1 );
    }
  }

  @Test
  public void aFilterReplacedDuringTheRunIsReported() throws Exception {
    for ( boolean replaced : new boolean[] { false, true } ) {
      ServerRun run = ServerRun.prepare( pack( "transformation", "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ),
        Map.of() ), tmp.newFolder().toPath(), new org.pentaho.di.core.logging.LogChannel( "t" ) );
      int from = KettleLogStore.getLastBufferLineNr();
      if ( replaced ) {
        KettleLogStore.getAppender().setFilter( e -> e );
      }
      try {
        run.ended();
      } finally {
        RunMasks.install();
      }
      assertEquals( replaced, KettleLogStore.getAppender().getBuffer( null, true, from ).toString()
        .contains( "replaced the log filter during the run " + RUN ) );
    }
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
    } catch ( RunCannotStart e ) {
      assertEquals( RunCannotStart.CANNOT_LOAD, e.reason() );
      assertTrue( e.plain(), e.plain().startsWith( "the pipeline couldn't be read" ) );
    }
    assertNoTempFolders();
    // A preview that isn't of a transformation's step, for 1 to 1000 rows, is refused before anything (CWDI-329).
    for ( Object[] bad : new Object[][] {
      { "transformation", Map.of( "step", "", "rows", 10 ), "names no step" },
      { "transformation", Map.of( "step", "log", "rows", 0 ), "rows" },
      { "transformation", Map.of( "step", "log", "rows", 1001 ), "rows" },
      { "job", Map.of( "step", "log", "rows", 10 ), "transformation" } } ) {
      next = pack( (String) bad[ 0 ], "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ),
        Map.of( "preview", bad[ 1 ] ) );
      try {
        start();
        fail( "started" );
      } catch ( ServerRunPackage.Refused e ) {
        assertTrue( e.getMessage(), e.getMessage().contains( (String) bad[ 2 ] ) );
      }
      assertNoTempFolders();
    }
    // A step that isn't there: nothing is kept or left behind.
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", trans( "load", "", "x" ) ),
      Map.of( "preview", Map.of( "step", "nowhere", "rows", 10 ) ) );
    try {
      start();
      fail( "started" );
    } catch ( RunCannotStart e ) {
      assertEquals( "CWDI-387: no worker has that step", RunCannotStart.CANNOT_LOAD, e.reason() );
      assertTrue( e.plain(), e.plain().contains( "nowhere" ) );
    }
    assertNull( PreviewRows.find( JOB_ID ) );
    assertNoTempFolders();
  }

  private static final String JOB_ID = "6f1c2d7e-0001-4a1b-8c2d-000000000001";

  @Test
  public void aPreviewRunsOnlyUpToItsStepAndKeepsItsRowsMaskedAndCapped() throws Exception {
    PreviewRows.clear();
    String five = trans( "load", "", "a=x${A}y", "b=${B}" ).replace( "<limit>1</limit>", "<limit>5</limit>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", five ),
      Map.of( "variables", Map.of( "A", SECRET, "B", TOKEN ), "preview", Map.of( "step", "vars", "rows", 3 ) ) );
    Trans t = runTrans();
    assertEquals( log( t.getLogChannelId() ), 0, t.getErrors() );
    assertNull( "the step after the preview's isn't there, so it never ran", t.findRunThread( "log" ) );
    assertEquals( 2, t.getTransMeta().nrSteps() );

    PreviewRows.Kept k = PreviewRows.find( JOB_ID );
    assertNotNull( k );
    assertTrue( k.awaitEnd( 10_000 ) );
    assertEquals( List.of( "f0", "f1" ), k.fields.stream().map( f -> f.get( "name" ) ).toList() );
    List<String> rows = k.rows();
    assertEquals( "capped at the preview's 3", 3, rows.size() );
    assertTrue( k.full() );
    for ( String row : rows ) {
      assertEquals( "[\"a=x***y\",\"b=***\"]", row );
      assertFalse( row.contains( SECRET ) );
      assertFalse( row.contains( TOKEN ) );
    }
    assertNull( k.error() );
    assertNoTempFolders();
    assertTrue( "handed over once", PreviewRows.take( JOB_ID, k ) );
    assertNull( PreviewRows.find( JOB_ID ) );
  }

  @Test
  public void aPreviewOfASourceStepAloneStillRunsIt() throws Exception {
    PreviewRows.clear();
    // No <GUI><draw>: left in no hop, an undrawn step isn't run by Kettle, so the preview marks it drawn.
    String four = trans( "load", "", "x" ).replace( "<limit>1</limit>", "<limit>4</limit>" );
    assertFalse( four.contains( "<draw>" ) );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", four ),
      Map.of( "preview", Map.of( "step", "rows", "rows", 10 ) ) );
    Trans t = runTrans();
    assertEquals( log( t.getLogChannelId() ), 0, t.getErrors() );
    assertEquals( 1, t.getTransMeta().nrSteps() );
    PreviewRows.Kept k = PreviewRows.find( JOB_ID );
    assertTrue( k.awaitEnd( 10_000 ) );
    assertEquals( "all 4 of the source's rows", 4, k.rows().size() );
    assertFalse( k.full() );
    assertNull( k.error() );
    assertNoTempFolders();
  }

  @Test
  public void aCappedPreviewOfAnEndlessSourceStopsAtOnceAndDoesntFail() throws Exception {
    PreviewRows.clear();
    String endless = trans( "load", "", "x" ).replace( "<limit>1</limit>", "<limit>10000000</limit>" )
      .replace( "<never_ending>N</never_ending>", "<never_ending>Y</never_ending>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", endless ),
      Map.of( "preview", Map.of( "step", "vars", "rows", 5 ), "limits", Map.of( "runSeconds", 60 ) ) );
    long began = System.currentTimeMillis();
    Trans t = runTrans();
    assertTrue( "stopped by the cap, not the 60 s limit", System.currentTimeMillis() - began < 20_000 );
    PreviewRows.Kept k = PreviewRows.find( JOB_ID );
    assertTrue( k.awaitEnd( 10_000 ) );
    assertEquals( 5, k.rows().size() );
    assertTrue( k.full() );
    assertNull( "a stop for the cap isn't a failure", k.error() );
    assertFalse( "it finishes, not stopped: Tray would report a stopped run as failed", t.isStopped() );
    assertEquals( Trans.STRING_FINISHED, t.getStatus() );
    assertEquals( 0, t.getErrors() );
    assertNoTempFolders();
  }

  @Test
  public void aPreviewKeepsNoMoreBytesThanItMay() {
    PreviewRows.Kept k = new PreviewRows.Kept( List.of(), 1000, 25 );
    assertTrue( k.add( "[\"0123456789\"]" ) );
    assertFalse( "a second row would pass 25 bytes", k.add( "[\"0123456789\"]" ) );
    assertTrue( k.full() );
    assertFalse( k.add( "[1]" ) );
    assertEquals( 1, k.rows().size() );
  }

  @Test
  public void aStepFedOnlyThroughADisabledHopIsLeftOut() throws Exception {
    PreviewRows.clear();
    String withDisabled = trans( "load", "", "x" )
      .replace( "<order>", "<order><hop><from>other</from><to>vars</to><enabled>N</enabled></hop>" )
      .replace( "</transformation>", "<step><name>other</name><type>RowGenerator</type><copies>1</copies><fields/><limit>1</limit>"
        + "<never_ending>N</never_ending></step></transformation>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", withDisabled ),
      Map.of( "preview", Map.of( "step", "vars", "rows", 3 ) ) );
    Trans t = runTrans();
    assertNull( "as on the Pentaho Server: a disabled hop doesn't feed the step", t.getTransMeta().findStep( "other" ) );
    assertNotNull( t.getTransMeta().findStep( "rows" ) );
    assertNoTempFolders();
  }

  @Test
  public void aBinaryValueIsntSentInAPreview() throws Exception {
    org.pentaho.di.core.row.RowMeta meta = new org.pentaho.di.core.row.RowMeta();
    meta.addValueMeta( new org.pentaho.di.core.row.value.ValueMetaBinary( "b" ) );
    meta.addValueMeta( new org.pentaho.di.core.row.value.ValueMetaString( "s" ) );
    Object[] row = { SECRET.getBytes( java.nio.charset.StandardCharsets.UTF_8 ), "x" + SECRET };
    assertEquals( "[null,\"x***\"]", KettleRowOpener.json( meta, row, v -> v.replace( SECRET, "***" ) ) );
    assertTrue( "other reads send binaries", KettleRowOpener.json( meta, row ).startsWith( "[\"" ) );
  }

  // ---- CWDI-387: what can't start anywhere says so, and Tray fails the job instead of trying the next worker.

  @Test
  public void aStepWithoutItsPluginCantStart() throws Exception {
    String missing = trans( "load", "", "x" ).replace( "<type>WriteToLog</type>", "<type>NoSuchPluginHere</type>" )
      .replace( "<name>log</name>", "<name>log " + SECRET.replace( "&", "&amp;" ) + "</name>" )
      .replace( "<to>log</to>", "<to>log " + SECRET.replace( "&", "&amp;" ) + "</to>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", missing ), Map.of() );
    RunCannotStart e = refused();
    assertEquals( e.plain(), RunCannotStart.MISSING_PLUGIN, e.reason() );
    assertTrue( e.plain(), e.plain().contains( "NoSuchPluginHere" ) );
    assertFalse( "the run's passwords are hidden", e.plain().contains( SECRET ) );
    assertNoTempFolders();
  }

  @Test
  public void anEntryWithoutItsPluginCantStart() throws Exception {
    String missing = job( "<specification_method>rep_name</specification_method><transname>load</transname>"
      + "<directory>/</directory>" ).replace( "<type>TRANS</type>", "<type>NO_SUCH_ENTRY</type>" );
    next = pack( "job", "/main.kjb", Map.of( "/main.kjb", missing ), Map.of() );
    RunCannotStart e = refused();
    assertEquals( e.plain(), RunCannotStart.MISSING_PLUGIN, e.reason() );
    assertTrue( e.plain(), e.plain().contains( "NO_SUCH_ENTRY" ) );
    assertNoTempFolders();
  }

  @Test
  public void aStepThatFailsToInitializeIsNamed() throws Exception {
    // A table input without a connection fails in init.
    String failing = trans( "load", "", "x" ).replace( "<type>WriteToLog</type>", "<type>TableInput</type><sql>select 1</sql>" )
      .replace( "<name>log</name>", "<name>log " + SECRET.replace( "&", "&amp;" ) + "</name>" )
      .replace( "<to>log</to>", "<to>log " + SECRET.replace( "&", "&amp;" ) + "</to>" );
    next = pack( "transformation", "/load.ktr", Map.of( "/load.ktr", failing ), Map.of() );
    RunCannotStart e = refused();
    assertEquals( e.plain(), RunCannotStart.STEPS_FAILED, e.reason() );
    assertTrue( e.plain(), e.plain().contains( "'log " ) );
    assertFalse( "the run's passwords are hidden", e.plain().contains( SECRET ) );
    assertNoTempFolders();
  }

  private RunCannotStart refused() throws Exception {
    try {
      start();
    } catch ( RunCannotStart e ) {
      return e;
    }
    fail( "started" );
    return null;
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
