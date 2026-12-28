/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.HexFormat;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;
import org.pentaho.di.trans.steps.textfileoutput.TextFileOutputMeta;

/**
 * A data service scan on the worker (CWDI-492), through {@code trayRows} with the real opener: a pipeline that reads
 * an H2 table with Table input, a service step, and a step after it that writes a file. Checks the Arrow answer, the
 * push-down on the pinned version, the run without it on another version, and that nothing after the service step
 * runs.
 */
public class ServiceScanTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SECRET = "worker-secret-0123456789";
  private static final String PATH = "/kettle/trayRows/";
  private static final long NOW = 1_765_500_000L;
  private static final String DB = "mem:hds492;DB_CLOSE_DELAY=-1";
  private static File dir;
  private static File ktr;
  private static File after;
  private static String version;
  /** The connection the pipeline uses, as the server puts it in a run's package. */
  private static String connection;
  private static Connection keepAlive;

  private final TraySignature signatures = new TraySignature();
  private int nonce;
  private int status;
  private byte[] answer;

  private static String oldHome;

  @BeforeClass
  public static void pipeline() throws Exception {
    // A scan run of the Pentaho Server (CWDI-513) keeps its package's files under KETTLE_HOME: a folder of the test's.
    org.junit.Assume.assumeTrue( "unset the environment variable KETTLE_HOME for these tests",
      System.getenv( "KETTLE_HOME" ) == null );
    oldHome = System.getProperty( "KETTLE_HOME" );
    System.setProperty( "KETTLE_HOME", Files.createTempDirectory( "hds-scan-home" ).toString() );
    KettleEnvironment.init( false );
    RunMasks.install();
    keepAlive = DriverManager.getConnection( "jdbc:h2:" + DB, "sa", "" );
    try ( Statement s = keepAlive.createStatement() ) {
      s.execute( "CREATE TABLE orders (\"id\" BIGINT, \"region\" VARCHAR(10), \"amount\" DECIMAL(12,2), \"order_day\" DATE)" );
      s.execute( "INSERT INTO orders SELECT X, CASE WHEN MOD(X, 4) = 0 THEN 'eu' ELSE 'us' END, X * 1.5, "
        + "DATEADD(DAY, X, DATE '2026-01-01') FROM SYSTEM_RANGE(1, 1000)" );
    }
    dir = Files.createTempDirectory( "hds-scan" ).toFile();
    after = new File( dir, "after" );
    TransMeta meta = new TransMeta();
    meta.setName( "orders_service" );
    DatabaseMeta db = new DatabaseMeta( "hds", "H2", "Native", "", DB, "-1", "sa", "" );
    meta.addDatabase( db );
    connection = db.getXML();
    TableInputMeta in = new TableInputMeta();
    in.setDefault();
    in.setDatabaseMeta( db );
    in.setSQL( "SELECT \"id\", \"region\", \"amount\", \"order_day\" FROM orders ORDER BY \"id\"" );
    StepMeta orders = new StepMeta( "orders", in );
    StepMeta service = new StepMeta( "service", new DummyTransMeta() );
    TextFileOutputMeta out = new TextFileOutputMeta();
    out.setDefault();
    out.setFileName( after.getAbsolutePath() );
    StepMeta write = new StepMeta( "write", out );
    for ( StepMeta s : List.of( orders, service, write ) ) {
      s.setDraw( true );
      meta.addStep( s );
    }
    meta.addTransHop( new TransHopMeta( orders, service ) );
    meta.addTransHop( new TransHopMeta( service, write ) );
    ktr = new File( dir, "orders.ktr" );
    Files.writeString( ktr.toPath(), meta.getXML(), StandardCharsets.UTF_8 );
    version = "sha256:" + HexFormat.of().formatHex( MessageDigest.getInstance( "SHA-256" )
      .digest( Files.readAllBytes( ktr.toPath() ) ) );
  }

  @AfterClass
  public static void cleanUp() throws Exception {
    KettleLogStore.getAppender().setFilter( null );
    RunMasks.clear(); // the scan runs' passwords stay masked for a while after their end; other tests need none

    if ( oldHome == null ) {
      System.clearProperty( "KETTLE_HOME" );
    } else {
      System.setProperty( "KETTLE_HOME", oldHome );
    }
    if ( keepAlive != null ) {
      keepAlive.close();
    }
    if ( dir == null ) {
      return;
    }
    for ( File f : dir.listFiles() ) {
      f.delete();
    }
    dir.delete();
  }

  @Before
  public void reset() {
    RunGate.reset();
    after.delete();
  }

  private static String body( String version, String pushDown, String more ) {
    return "{\"trayJobId\":\"0b6f4c1e-8f6a-4d55-9a54-0a3f1c2d3e4f\",\"kind\":\"trans\","
      + "\"source\":{\"type\":\"file\",\"path\":" + JSON.valueToTree( ktr.getAbsolutePath() ) + "},\"step\":\"service\","
      + "\"maxRows\":100000,\"maxBytes\":100000000,\"maxSeconds\":60,\"format\":\"arrow\",\"scan\":{"
      + "\"service\":\"sales.orders\",\"version\":\"" + version + "\",\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"},"
      + "{\"name\":\"region\",\"type\":\"VARCHAR\"},{\"name\":\"amount\",\"type\":\"DECIMAL\",\"precision\":12,\"scale\":2},"
      + "{\"name\":\"order_day\",\"type\":\"DATE\"}],\"pushDown\":" + pushDown + ( more == null ? "" : "," + more ) + "}}";
  }

  private static final String PUSH = "{\"step\":\"orders\",\"kind\":\"TABLE_INPUT\",\"columns\":[\"id\",\"region\","
    + "\"amount\",\"order_day\"],\"filters\":[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"eu\"]},"
    + "{\"column\":\"order_day\",\"op\":\"LT\",\"values\":[20554]}],\"limit\":null,\"fieldTypes\":{\"order_day\":\"DATE\"}}";

  record Answer( List<Object[]> rows, VectorSchemaRoot schemaOf, List<ArrowType> types, JsonNode end ) {
  }

  private Answer call( String body ) throws Exception {
    return call( body, new KettleRowOpener( null ) );
  }

  private Answer call( String body, TrayRowsServlet.Opener opener ) throws Exception {
    String signature = TraySignature.sign( TraySignature.key( SECRET ), "POST", PATH, NOW,
      String.format( "nonce-%012d", ++nonce ), body.getBytes( StandardCharsets.UTF_8 ) );
    // a worker set up for runs of the Pentaho Server reads only theirs, and the other way round
    boolean serverRun = body.contains( "\"source\":{\"type\":\"server\"}" );
    TrayRowsServlet servlet = new TrayRowsServlet( opener, () -> true, signatures, () -> SECRET,
      () -> NOW, System::currentTimeMillis, () -> serverRun, () -> Integer.MAX_VALUE );
    HttpServletRequest request = mock( HttpServletRequest.class );
    HttpServletResponse response = mock( HttpServletResponse.class );
    byte[] bytes = body.getBytes( StandardCharsets.UTF_8 );
    ByteArrayInputStream in = new ByteArrayInputStream( bytes );
    when( request.getMethod() ).thenReturn( "POST" );
    when( request.isSecure() ).thenReturn( true );
    when( request.getRequestURI() ).thenReturn( PATH );
    when( request.getHeader( TraySignature.HEADER ) ).thenReturn( signature );
    when( request.getContentLength() ).thenReturn( bytes.length );
    when( request.getInputStream() ).thenReturn( new ServletInputStream() {
      @Override public int read() {
        return in.read();
      }
      @Override public boolean isFinished() {
        return in.available() == 0;
      }
      @Override public boolean isReady() {
        return true;
      }
      @Override public void setReadListener( jakarta.servlet.ReadListener listener ) {
      }
    } );
    StringWriter writer = new StringWriter();
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    when( response.getWriter() ).thenReturn( new PrintWriter( writer ) );
    when( response.getOutputStream() ).thenReturn( new ServletOutputStream() {
      @Override public void write( int b ) {
        stream.write( b );
      }
      @Override public void write( byte[] b, int off, int len ) {
        stream.write( b, off, len );
      }
      @Override public boolean isReady() {
        return true;
      }
      @Override public void setWriteListener( WriteListener listener ) {
      }
    } );
    servlet.doGet( request, response );
    ArgumentCaptor<Integer> code = ArgumentCaptor.forClass( Integer.class );
    org.mockito.Mockito.verify( response, org.mockito.Mockito.atLeastOnce() ).setStatus( code.capture() );
    status = code.getValue();
    answer = stream.toByteArray();
    if ( status != 200 ) {
      return new Answer( List.of(), null, List.of(), JSON.readTree( writer.toString() ) );
    }
    List<Object[]> rows = new ArrayList<>();
    List<ArrowType> types = new ArrayList<>();
    ByteArrayInputStream all = new ByteArrayInputStream( answer );
    try ( BufferAllocator a = new RootAllocator(); ArrowStreamReader r = new ArrowStreamReader( all, a ) ) {
      VectorSchemaRoot root = r.getVectorSchemaRoot();
      root.getSchema().getFields().forEach( f -> types.add( f.getType() ) );
      while ( r.loadNextBatch() ) {
        for ( int i = 0; i < root.getRowCount(); i++ ) {
          rows.add( new Object[] { ( (BigIntVector) root.getVector( 0 ) ).getObject( i ),
            String.valueOf( ( (VarCharVector) root.getVector( 1 ) ).getObject( i ) ),
            ( (DecimalVector) root.getVector( 2 ) ).getObject( i ),
            ( (DateDayVector) root.getVector( 3 ) ).getObject( i ) } );
        }
      }
      String end = new String( all.readAllBytes(), StandardCharsets.UTF_8 ).strip();
      return new Answer( rows, null, types, end.isEmpty() ? null : JSON.readTree( end ) );
    }
  }

  @Test
  public void onThePinnedVersionTheFiltersRunInTheDatabase() throws Exception {
    Answer a = call( body( version, PUSH, null ) );
    assertEquals( 200, status );
    assertEquals( List.of( new ArrowType.Int( 64, true ), ArrowType.Utf8.INSTANCE, new ArrowType.Decimal( 12, 2, 128 ),
      new ArrowType.Date( DateUnit.DAY ) ), a.types() );
    // region = 'eu' is every 4th id; day < 2026-04-11 (day 20554) is id < 100: so 24 rows, only if pushed down
    assertEquals( 24, a.rows().size() );
    for ( Object[] r : a.rows() ) {
      assertEquals( "eu", r[ 1 ] );
      assertEquals( 0, (Long) r[ 0 ] % 4 );
      assertEquals( new BigDecimal( (Long) r[ 0 ] ).multiply( new BigDecimal( "1.5" ) ).setScale( 2 ), r[ 2 ] );
    }
    assertEquals( 4L, a.rows().get( 0 )[ 0 ] );
    assertEquals( 24, a.end().get( "rows" ).asInt() );
    assertTrue( a.end().get( "error" ).isNull() );
    assertEquals( "applied", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertFalse( "the step after the service step didn't run", after.exists() || new File( dir, "after.txt" ).exists() );
  }

  private static final String RUN = "8f6d2c1e-5b7a-4e3d-9c2f-1a0b3c4d5e6f";
  private static final String RUN_TOKEN = "run-token-for-scan-tests";

  /** The body Tray sends for a scan run of the Pentaho Server: no path, the run instead. */
  private static String serverBody( String version, String pushDown ) {
    return body( version, pushDown, null ).replace( "\"source\":{\"type\":\"file\",\"path\":"
      + JSON.valueToTree( ktr.getAbsolutePath() ) + "}", "\"source\":{\"type\":\"server\"},\"runId\":\"" + RUN
      + "\",\"attempt\":1,\"serverUrl\":\"https://s/pentaho\"" );
  }

  /** What the server seals for the worker: the pipeline at the version the service pins. */
  private static ServerRunPackage pack( String kind, Map<String, Object> more ) throws Exception {
    Map<String, Object> p = new HashMap<>( Map.of( "version", 1, "runId", RUN, "attempt", 1, "workerId", "w1",
      "token", RUN_TOKEN, "server", "https://s/pentaho", "kind", kind, "main", "/public/hds/orders.ktr",
      "pipelines", Map.of( "/public/hds/orders.ktr", Files.readString( ktr.toPath() ) ) ) );
    p.put( "limits", Map.of( "runSeconds", 60 ) );
    p.put( "connections", List.of( connection ) );
    p.putAll( more );
    return JSON.readValue( JSON.writeValueAsBytes( p ), ServerRunPackage.class );
  }

  @Test
  public void aScanRunOfTheServerReadsThePipelineFromItsPackage() throws Exception {
    ServerRunPackage sealed = pack( "transformation", Map.of() );
    List<String> asked = new ArrayList<>();
    Answer a = call( serverBody( "1.4", PUSH ), new KettleRowOpener( null, r -> {
      asked.add( r.runId + "/" + r.attempt );
      return sealed;
    } ) );
    assertEquals( 200, status );
    assertEquals( List.of( RUN + "/1" ), asked );
    // The server sealed the pinned version: the filters are pushed down, as on a file of that version.
    assertEquals( 24, a.rows().size() );
    assertEquals( "applied", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertTrue( a.end().get( "error" ).isNull() );
    assertFalse( "the step after the service step didn't run", after.exists() || new File( dir, "after.txt" ).exists() );
    java.nio.file.Path runs = ServerRunFiles.inKettleHome( "w1" );
    try ( java.util.stream.Stream<java.nio.file.Path> left = Files.exists( runs ) ? Files.list( runs )
      : java.util.stream.Stream.empty() ) {
      assertEquals( "the run's files are gone once the read ends", 0, left.count() );
    }
  }

  @Test
  public void aPackageThatIsNoTransformationToReadIsRefused() throws Exception {
    for ( ServerRunPackage p : List.of( pack( "job", Map.of() ),
      pack( "transformation", Map.of( "preview", Map.of( "step", "service", "rows", 10 ) ) ) ) ) {
      Answer a = call( serverBody( "1.4", PUSH ), new KettleRowOpener( null, r -> p ) );
      assertEquals( 500, status );
      assertEquals( "start_failed", a.end().get( "error" ).asText() );
    }
  }

  @Test
  public void aRefusedClaimEndsTheScanBeforeAnyRow() throws Exception {
    Answer a = call( serverBody( "1.4", PUSH ), new KettleRowOpener( null, r -> {
      throw new ServerRunPackage.Refused( "the Pentaho Server doesn't give this worker the run (HTTP 404)" );
    } ) );
    assertEquals( 500, status );
    assertEquals( "start_failed", a.end().get( "error" ).asText() );
    assertTrue( a.end().get( "message" ).asText().contains( "refused" ) );
  }

  @Test
  public void aRunOfTheServerIsReadOnlyAsAScan() throws Exception {
    String plain = serverBody( "1.4", PUSH ).replaceAll( ",\"format\":\"arrow\",\"scan\":\\{.*\\}\\}$", "}" );
    Answer a = call( plain, new KettleRowOpener( null, r -> {
      throw new AssertionError( "nothing is claimed" );
    } ) );
    assertEquals( 500, status );
    assertEquals( "start_failed", a.end().get( "error" ).asText() );
  }

  @Test
  public void onAnotherVersionThePipelineRunsWithoutPushDownAndSaysSo() throws Exception {
    Answer a = call( body( "sha256:0000", PUSH, null ) );
    assertEquals( 200, status );
    assertEquals( 1000, a.rows().size() );
    assertEquals( "version_mismatch", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertTrue( a.end().get( "error" ).isNull() );
  }

  @Test
  public void aQuoteInAValueStaysInTheValue() throws Exception {
    Answer a = call( body( version, PUSH.replace( "\"values\":[\"eu\"]",
      "\"values\":[\"eu' OR '1'='1\"]" ), null ) );
    assertEquals( 200, status );
    assertEquals( 0, a.rows().size() );
    assertTrue( a.end().get( "error" ).isNull() );
  }

  @Test
  public void theScansLimitEndsItNormally() throws Exception {
    Answer a = call( body( "sha256:0000", PUSH, "\"limit\":7" ) );
    assertEquals( 7, a.rows().size() );
    assertTrue( a.end().get( "error" ).isNull() );
    assertNull( a.end().get( "stoppedBy" ).textValue() );
  }

  @Test
  public void traysRowLimitIsReportedAsSuch() throws Exception {
    Answer a = call( body( "sha256:0000", PUSH, null ).replace( "\"maxRows\":100000", "\"maxRows\":10" ) );
    assertEquals( 10, a.rows().size() );
    assertEquals( "maxRows", a.end().get( "stoppedBy" ).asText() );
  }

  @Test
  public void aColumnTheStepDoesntHaveStopsTheScanBeforeAnyRow() throws Exception {
    Answer a = call( body( version, "null", null ).replace( "\"name\":\"order_day\"", "\"name\":\"nope\"" ) );
    assertEquals( 500, status );
    assertEquals( "start_failed", a.end().get( "error" ).asText() );
  }

  @Test
  public void aValueThatDoesntFitItsTypeFailsTheScan() throws Exception {
    Answer a = call( body( "sha256:0000", "null", null ).replace( "\"precision\":12,\"scale\":2",
      "\"precision\":12,\"scale\":0" ) );
    assertEquals( 200, status );
    assertTrue( a.end().get( "error" ).asText(), a.end().get( "error" ).asText().contains( "failed" ) );
  }

  @Test
  public void aScanIsArrowAndArrowIsAScan() throws Exception {
    call( body( version, PUSH, null ).replace( "\"format\":\"arrow\",", "" ) );
    assertEquals( 400, status );
    call( body( version, PUSH, null ).replace( "\"type\":\"BIGINT\"", "\"type\":\"LONG\"" ) );
    assertEquals( 400, status );
  }

  // ------------------------------------------------------------------ CWDI-511: a pushed LIMIT stops at the service step

  @Test
  public void withEveryFilterAppliedTheScanStopsAfterStopAfterRows() throws Exception {
    Answer a = call( body( version, PUSH.replace( "\"limit\":null", "\"limit\":null,\"stopAfter\":5" ), null ) );
    assertEquals( String.valueOf( a.end() ), 200, status );
    assertEquals( 5, a.rows().size() );
    for ( Object[] r : a.rows() ) {
      assertEquals( "eu", r[ 1 ] ); // every row reaching the service step meets the pushed filters
    }
    assertEquals( 5, a.end().get( "rows" ).asInt() );
    assertTrue( a.end().get( "error" ).isNull() );
    assertTrue( "not a cut: the query needs no more", a.end().get( "stoppedBy" ).isNull() );
    assertEquals( "applied", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertTrue( a.end().get( "pushDown" ).get( "notes" ).toString(),
      a.end().get( "pushDown" ).get( "notes" ).toString().contains( "stops after 5 rows at the service step" ) );
  }

  @Test
  public void aFilterLeftOutKeepsEveryRow() throws Exception {
    String withUnwritable = PUSH.replace( "\"filters\":[", "\"filters\":[{\"column\":\"region\",\"op\":\"LIKE_PREFIX\","
      + "\"values\":[5]}," ).replace( "\"limit\":null", "\"limit\":null,\"stopAfter\":5" );
    Answer a = call( body( version, withUnwritable, null ) );
    assertEquals( String.valueOf( a.end() ), 200, status );
    assertEquals( 24, a.rows().size() ); // the two other filters, but no stop: the engine still filters these rows
    assertTrue( a.end().get( "pushDown" ).get( "notes" ).toString(),
      a.end().get( "pushDown" ).get( "notes" ).toString().contains( "no stop after 5 rows" ) );
  }

  @Test
  public void onAnotherVersionStopAfterIsIgnored() throws Exception {
    Answer a = call( body( "sha256:0000", PUSH.replace( "\"limit\":null", "\"limit\":null,\"stopAfter\":5" ), null ) );
    assertEquals( 200, status );
    assertEquals( 1000, a.rows().size() ); // nothing applied: the filters weren't, so neither is the stop
    assertEquals( "version_mismatch", a.end().get( "pushDown" ).get( "state" ).asText() );
  }

  // ------------------------------------------------------------------ CWDI-510: the pinned repository revision

  /** The body for a scan of a repository pipeline, pinned to {@code revision}. */
  private static String repositoryBody( String revision ) {
    return body( revision, PUSH, null ).replace( "\"source\":{\"type\":\"file\",\"path\":"
      + JSON.valueToTree( ktr.getAbsolutePath() ) + "}", "\"source\":{\"type\":\"repository\",\"path\":"
      + "\"/public/hds/orders\",\"repository\":\"helix\"}" );
  }

  /**
   * A repository with two revisions of the pipeline: 1.0, the one the service was published from, and 1.1, the current
   * one, whose Table input reads only region 'us'. Revision 0.9 was removed from the history. With {@code versions}
   * false the repository keeps no versions and loads 1.1 whatever is asked.
   */
  private static org.pentaho.di.www.SlaveServerConfig repository( boolean versions, List<String> asked )
    throws Exception {
    org.pentaho.di.repository.Repository repo = mock( org.pentaho.di.repository.Repository.class );
    org.pentaho.di.repository.RepositoryDirectory root = new org.pentaho.di.repository.RepositoryDirectory();
    org.pentaho.di.repository.RepositoryDirectory pub = new org.pentaho.di.repository.RepositoryDirectory( root, "public" );
    root.addSubdirectory( pub );
    org.pentaho.di.repository.RepositoryDirectory hds = new org.pentaho.di.repository.RepositoryDirectory( pub, "hds" );
    pub.addSubdirectory( hds );
    when( repo.loadRepositoryDirectoryTree() ).thenReturn( root );
    when( repo.getBowl() ).thenReturn( org.pentaho.di.core.bowl.DefaultBowl.getInstance() );
    org.pentaho.di.repository.ObjectId id = new org.pentaho.di.repository.StringObjectId( "orders-id" );
    when( repo.getTransformationID( org.mockito.ArgumentMatchers.eq( "orders" ),
      org.mockito.ArgumentMatchers.any() ) ).thenReturn( id );
    when( repo.loadTransformation( org.mockito.ArgumentMatchers.eq( id ), org.mockito.ArgumentMatchers.any() ) )
      .thenAnswer( inv -> {
        String label = inv.getArgument( 1 );
        asked.add( String.valueOf( label ) );
        String revision = !versions || label == null ? "1.1" : label;
        if ( "0.9".equals( revision ) ) {
          throw new org.pentaho.di.core.exception.KettleException( "no version 0.9 of orders-id" );
        }
        TransMeta meta = new TransMeta( ktr.getAbsolutePath() );
        if ( revision.equals( "1.1" ) ) {
          ( (TableInputMeta) meta.findStep( "orders" ).getStepMetaInterface() ).setSQL(
            "SELECT \"id\", \"region\", \"amount\", \"order_day\" FROM orders WHERE \"region\" = 'us' ORDER BY \"id\"" );
        }
        org.pentaho.di.repository.ObjectRevision r = mock( org.pentaho.di.repository.ObjectRevision.class );
        when( r.getName() ).thenReturn( revision );
        meta.setObjectRevision( r );
        return meta;
      } );
    org.pentaho.di.www.SlaveServerConfig config = mock( org.pentaho.di.www.SlaveServerConfig.class );
    when( config.getRepositoryId() ).thenReturn( "helix" );
    when( config.getRepository() ).thenReturn( repo );
    return config;
  }

  @Test
  public void aScanOfARepositoryPipelineRunsThePinnedRevisionWithPushDown() throws Exception {
    List<String> asked = new java.util.ArrayList<>();
    Answer a = call( repositoryBody( "1.0" ), new KettleRowOpener( repository( true, asked ) ) );
    assertEquals( String.valueOf( a.end() ), 200, status );
    assertEquals( List.of( "1.0" ), asked );
    // revision 1.0 reads every region; the current 1.1 would give no 'eu' row at all
    assertEquals( 24, a.rows().size() );
    for ( Object[] r : a.rows() ) {
      assertEquals( "eu", r[ 1 ] );
    }
    assertEquals( "applied", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertTrue( a.end().get( "error" ).isNull() );
  }

  @Test
  public void aScanPinnedToTheCurrentRevisionLoadsThatRevisionToo() throws Exception {
    List<String> asked = new java.util.ArrayList<>();
    Answer a = call( repositoryBody( "1.1" ), new KettleRowOpener( repository( true, asked ) ) );
    assertEquals( String.valueOf( a.end() ), 200, status );
    assertEquals( List.of( "1.1" ), asked );
    assertEquals( 0, a.rows().size() ); // 1.1 reads only 'us'; the pushed filter asks for 'eu'
    assertEquals( "applied", a.end().get( "pushDown" ).get( "state" ).asText() );
  }

  @Test
  public void aRevisionTheRepositoryNoLongerHasFailsTheScanNamingIt() throws Exception {
    List<String> asked = new java.util.ArrayList<>();
    Answer a = call( repositoryBody( "0.9" ), new KettleRowOpener( repository( true, asked ) ) );
    assertEquals( 500, status );
    assertEquals( List.of( "0.9", "null" ), asked ); // the current one loads: so it's the revision that's gone
    assertEquals( "start_failed", a.end().get( "error" ).asText() );
    String m = a.end().get( "message" ).asText();
    assertTrue( m, m.contains( "pins revision 0.9 of /public/hds/orders" ) && m.contains( "publish the service again" ) );
    assertTrue( a.rows().isEmpty() );
  }

  @Test
  public void aRepositoryWithoutVersionsRunsItsOneCopyWithoutPushDown() throws Exception {
    List<String> asked = new java.util.ArrayList<>();
    Answer a = call( repositoryBody( "1.0" ), new KettleRowOpener( repository( false, asked ) ) );
    assertEquals( String.valueOf( a.end() ), 200, status );
    assertEquals( "version_mismatch", a.end().get( "pushDown" ).get( "state" ).asText() );
    assertEquals( 750, a.rows().size() ); // all of 1.1's 'us' rows: the engine applies the query
    assertTrue( a.end().get( "error" ).isNull() );
  }

  @Test
  public void aFilePipelineIsStillLoadedAsItIs() {
    assertNull( KettleRunStarter.pinnedRevision( version ) );
    assertNull( KettleRunStarter.pinnedRevision( null ) );
    assertEquals( "1.0", KettleRunStarter.pinnedRevision( "1.0" ) );
  }
}
