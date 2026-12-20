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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;
import org.w3c.dom.Node;

public class TrayConfigTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Map<String, String> env;
  private TrayWorkerIdStore ids;
  private SlaveServer slave;

  @BeforeClass
  public static void initEncr() throws KettleException {
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void setUp() throws Exception {
    env = new HashMap<>();
    ids = new TrayWorkerIdStore( tmp.getRoot().toPath().resolve( ".kettle" ).resolve( TrayWorkerIdStore.FILE_NAME ) );
    slave = new SlaveServer( "worker-01", "worker-01.internal", "8081", null, null );
  }

  private static TraySettings xml( String trayBlock ) throws Exception {
    String doc = "<slave_config>" + trayBlock + "</slave_config>";
    Node root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
      .parse( new ByteArrayInputStream( doc.getBytes( StandardCharsets.UTF_8 ) ) ).getDocumentElement();
    Node tray = null;
    for ( Node n = root.getFirstChild(); n != null; n = n.getNextSibling() ) {
      if ( TraySettings.XML_TAG.equals( n.getNodeName() ) ) {
        tray = n;
      }
    }
    return TraySettings.fromXml( tray );
  }

  private TrayConfig resolve( TraySettings file ) throws KettleException {
    return TrayConfig.resolve( env, file, slave, ids );
  }

  private void assertInvalid( TraySettings file, String... expectedFragments ) {
    try {
      resolve( file );
      fail( "expected an invalid Tray configuration" );
    } catch ( KettleException e ) {
      for ( String fragment : expectedFragments ) {
        assertTrue( "message should mention '" + fragment + "': " + e.getMessage(),
          e.getMessage().contains( fragment ) );
      }
    }
  }

  @Test
  public void offWithoutAUrlAndTouchesNothing() throws Exception {
    TrayConfig config = resolve( xml( "" ) );
    assertSame( TrayConfig.disabled(), config );
    assertFalse( config.isEnabled() );
    assertFalse( "no worker id file without Tray", Files.exists( ids.getFile() ) );
  }

  @Test
  public void aBlockWithOnlySettingsButNoUrlIsOff() throws Exception {
    assertFalse( resolve( xml( "<tray><slots>4</slots></tray>" ) ).isEnabled() );
  }

  @Test
  public void runLogsOverHttpAreOffUnlessSet() throws Exception {
    String block = "<tray><url>http://tray:8070</url><token>t</token><worker_id>w</worker_id>%s</tray>";
    assertFalse( resolve( xml( String.format( block, "" ) ) ).isLogAllowHttp() );
    assertTrue( resolve( xml( String.format( block, "<log_allow_http>Y</log_allow_http>" ) ) ).isLogAllowHttp() );
  }

  @Test
  public void waitingForRunsBeforeStoppingIsOffUnlessSet() throws Exception {
    String block = "<tray><url>http://tray:8070</url><token>t</token><worker_id>w</worker_id>%s</tray>";
    assertEquals( 0, resolve( xml( String.format( block, "" ) ) ).getShutdownWaitSeconds() );
    assertEquals( 0, resolve( xml( String.format( block, "<shutdown_wait_seconds>0</shutdown_wait_seconds>" ) ) )
      .getShutdownWaitSeconds() );
    assertEquals( 600, resolve( xml( String.format( block, "<shutdown_wait_seconds>600</shutdown_wait_seconds>" ) ) )
      .getShutdownWaitSeconds() );
    try {
      resolve( xml( String.format( block, "<shutdown_wait_seconds>-5</shutdown_wait_seconds>" ) ) );
      org.junit.Assert.fail( "a negative wait" );
    } catch ( org.pentaho.di.core.exception.KettleException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "shutdown_wait_seconds" ) );
    }
  }

  private static final String SERVER_RUNS = "<tray><url>%s</url><token>t</token><worker_id>w</worker_id>"
    + "<advertised_url>%s</advertised_url><server_runs_only>Y</server_runs_only><pentaho_servers>%s</pentaho_servers></tray>";
  private static final String TRAY = "https://tray.internal:8443";
  private static final String WORKER = "https://worker-01.internal:8081";
  private static final String SERVER = "https://pentaho.internal:8443/pentaho";

  @Test
  public void runsOfThePentahoServerAreOffUnlessSet() throws Exception {
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>t</token><worker_id>w</worker_id></tray>" ) );
    assertFalse( config.isServerRunsOnly() );
    assertTrue( config.getPentahoServers().isEmpty() );
  }

  @Test
  public void aWorkerForServerRunsNamesItsServers() throws Exception {
    TrayConfig config = resolve( xml( String.format( SERVER_RUNS, TRAY, WORKER, SERVER + "/, http://localhost:8080/pentaho" ) ) );
    assertTrue( config.isServerRunsOnly() );
    assertEquals( java.util.List.of( SERVER, "http://localhost:8080/pentaho" ), config.getPentahoServers() );
    env.put( TrayConfig.ENV_PENTAHO_SERVERS, "https://other.internal/pentaho" );
    assertEquals( java.util.List.of( "https://other.internal/pentaho" ),
      resolve( xml( String.format( SERVER_RUNS, TRAY, WORKER, SERVER ) ) ).getPentahoServers() );
  }

  @Test
  public void aWorkerForServerRunsNeedsSafeLinksAndAServer() throws Exception {
    assertInvalid( xml( String.format( SERVER_RUNS, TRAY, WORKER, "" ) ), "names no server" );
    assertInvalid( xml( String.format( SERVER_RUNS, "http://tray.internal:8070", WORKER, SERVER ) ), "https url for Tray" );
    assertInvalid( xml( String.format( SERVER_RUNS, TRAY, "http://worker-01.internal:8081", SERVER ) ), "https advertised_url" );
    for ( String bad : new String[] { "http://pentaho.internal:8080/pentaho", "http://127.0.0.1.evil.example/pentaho",
      "http://localhost.evil.example/pentaho", "http://[::2]/pentaho" } ) {
      assertInvalid( xml( String.format( SERVER_RUNS, TRAY, WORKER, bad ) ), "pentaho_servers must be https" );
    }
    for ( String bad : new String[] { "https://user:secret@pentaho.internal/pentaho", "https://pentaho.internal/pentaho?a=b",
      "https://pentaho.internal/pentaho#x" } ) {
      assertInvalid( xml( String.format( SERVER_RUNS, TRAY, WORKER, bad ) ), "without a login" );
    }
  }

  @Test
  public void readsTheTrayBlock() throws Exception {
    TrayConfig config = resolve( xml( "<tray>"
      + "<enabled>Y</enabled><url>https://tray.internal:8443/</url><token>s3cret</token>"
      + "<advertised_url>https://worker-01.example:8081</advertised_url><worker_id>worker-01</worker_id>"
      + "<slots>6</slots><labels>region=eu-west, tier=heavy</labels><heartbeat_seconds>20</heartbeat_seconds>"
      + "<fail_on_error>Y</fail_on_error></tray>" ) );

    assertTrue( config.isEnabled() );
    assertEquals( "https://tray.internal:8443", config.getUrl() );
    assertEquals( "s3cret", config.getToken() );
    assertEquals( "https://worker-01.example:8081", config.getAdvertisedUrl() );
    assertEquals( "worker-01", config.getWorkerId() );
    assertEquals( 6, config.getSlots() );
    assertEquals( "eu-west", config.getLabels().get( "region" ) );
    assertEquals( "heavy", config.getLabels().get( "tier" ) );
    assertEquals( 20, config.getHeartbeatSeconds() );
    assertTrue( config.isFailOnError() );
  }

  @Test
  public void defaultsWhenOnlyUrlAndTokenAreSet() throws Exception {
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>t</token></tray>" ) );
    assertTrue( "enabled defaults to Y when a url is set", config.isEnabled() );
    assertEquals( "http://worker-01.internal:8081", config.getAdvertisedUrl() );
    assertEquals( Runtime.getRuntime().availableProcessors(), config.getSlots() );
    assertEquals( TrayConfig.DEFAULT_HEARTBEAT_SECONDS, config.getHeartbeatSeconds() );
    assertTrue( config.getLabels().isEmpty() );
    assertFalse( config.isFailOnError() );
  }

  @Test
  public void environmentBeatsTheConfigFile() throws Exception {
    env.put( TrayConfig.ENV_URL, "https://tray-from-env:8443" );
    env.put( TrayConfig.ENV_SLOTS, "2" );
    env.put( TrayConfig.ENV_LABELS, "tier=light" );
    env.put( TrayConfig.ENV_WORKER_ID, "pod-abc-123" );
    env.put( TrayConfig.ENV_ADVERTISED_URL, "http://pod-abc-123.carte.svc:8081" );
    TrayConfig config = resolve( xml(
      "<tray><url>https://tray-from-file:8443</url><token>t</token><slots>8</slots><labels>tier=heavy</labels>"
        + "<worker_id>file-id</worker_id></tray>" ) );

    assertEquals( "https://tray-from-env:8443", config.getUrl() );
    assertEquals( 2, config.getSlots() );
    assertEquals( "light", config.getLabels().get( "tier" ) );
    assertEquals( "pod-abc-123", config.getWorkerId() );
    assertEquals( "http://pod-abc-123.carte.svc:8081", config.getAdvertisedUrl() );
    assertEquals( "t", config.getToken() );
  }

  @Test
  public void blankValuesFallThroughToTheNextSource() throws Exception {
    env.put( TrayConfig.ENV_URL, "   " );
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>t</token></tray>" ) );
    assertEquals( "http://tray:8070", config.getUrl() );
  }

  @Test
  public void enabledNTurnsItOffWithoutRemovingTheBlock() throws Exception {
    env.put( TrayConfig.ENV_ENABLED, "N" );
    assertFalse( resolve( xml( "<tray><url>http://tray:8070</url><token>t</token></tray>" ) ).isEnabled() );
  }

  @Test
  public void anEncryptedTokenIsDecrypted() throws Exception {
    String encrypted = Encr.encryptPasswordIfNotUsingVariables( "the-real-token" );
    assertTrue( encrypted.startsWith( Encr.PASSWORD_ENCRYPTED_PREFIX ) );
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>" + encrypted + "</token></tray>" ) );
    assertEquals( "the-real-token", config.getToken() );
  }

  @Test
  public void advertisedUrlFollowsSslAndReplacesAWildcardBind() throws Exception {
    slave.setSslMode( true );
    assertEquals( "https://worker-01.internal:8081", TrayConfig.defaultAdvertisedUrl( slave ) );

    SlaveServer wildcard = new SlaveServer( "w", "0.0.0.0", "8081", null, null );
    assertEquals( "http://" + Const.getHostname() + ":8081", TrayConfig.defaultAdvertisedUrl( wildcard ) );

    SlaveServer ipv6 = new SlaveServer( "w", "fd00::17", "8081", null, null );
    assertEquals( "http://[fd00::17]:8081", TrayConfig.defaultAdvertisedUrl( ipv6 ) );

    assertNull( TrayConfig.defaultAdvertisedUrl( null ) );
  }

  @Test
  public void aGeneratedWorkerIdIsKeptAcrossRestarts() throws Exception {
    TraySettings file = xml( "<tray><url>http://tray:8070</url><token>t</token></tray>" );
    String first = resolve( file ).getWorkerId();
    assertTrue( first, first.startsWith( "carte-" ) );
    assertTrue( Files.exists( ids.getFile() ) );

    String second = resolve( file ).getWorkerId();
    assertEquals( first, second );
  }

  @Test
  public void aCorruptWorkerIdFileIsReplaced() throws Exception {
    Path file = ids.getFile();
    Files.createDirectories( file.getParent() );
    Files.write( file, "not a valid id!".getBytes( StandardCharsets.UTF_8 ) );
    String id = resolve( xml( "<tray><url>http://tray:8070</url><token>t</token></tray>" ) ).getWorkerId();
    assertTrue( id.startsWith( "carte-" ) );
    assertEquals( id, new String( Files.readAllBytes( file ), StandardCharsets.UTF_8 ).trim() );
  }

  @Test
  public void anUnwritableWorkerIdFileStillGivesAnId() throws Exception {
    Path blocker = tmp.newFile( "not-a-dir" ).toPath();
    TrayWorkerIdStore store = new TrayWorkerIdStore( blocker.resolve( TrayWorkerIdStore.FILE_NAME ) );
    String id = store.getOrCreate();
    assertTrue( id.startsWith( "carte-" ) );
  }

  @Test
  public void everyProblemIsReportedAtOnce() throws Exception {
    assertInvalid( xml( "<tray><url>ftp://tray</url><slots>zero</slots><heartbeat_seconds>0</heartbeat_seconds>"
        + "<labels>region</labels><fail_on_error>maybe</fail_on_error><worker_id>bad id</worker_id></tray>" ),
      "url must be an http or https URL", "no registration token", "slots must be", "heartbeat_seconds must be",
      "label 'region'", "fail_on_error must be Y or N", "worker_id 'bad id'" );
    assertFalse( "nothing written for an invalid config", Files.exists( ids.getFile() ) );
  }

  @Test
  public void enabledWithoutAUrlIsAnError() throws Exception {
    assertInvalid( xml( "<tray><enabled>Y</enabled><token>t</token></tray>" ), "no Tray url" );
  }

  @Test
  public void aBlankTokenCountsAsMissing() throws Exception {
    assertInvalid( xml( "<tray><url>http://tray:8070</url><token>   </token></tray>" ),
      "no registration token" );
  }

  @Test
  public void toStringNeverShowsTheToken() throws Exception {
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>s3cret-value</token></tray>" ) );
    assertFalse( config.toString(), config.toString().contains( "s3cret-value" ) );
    assertTrue( config.toString().contains( "token=****" ) );
    assertEquals( "TrayConfig[disabled]", TrayConfig.disabled().toString() );
  }

  @Test
  public void labelsAreReadOnly() throws Exception {
    TrayConfig config = resolve( xml( "<tray><url>http://tray:8070</url><token>t</token><labels>a=1</labels></tray>" ) );
    try {
      config.getLabels().put( "b", "2" );
      fail( "labels should be read-only" );
    } catch ( UnsupportedOperationException expected ) {
      // ok
    }
  }
}
