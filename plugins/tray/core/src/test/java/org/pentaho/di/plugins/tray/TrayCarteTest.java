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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.pentaho.di.plugins.tray.StubTray.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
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
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;
import org.pentaho.di.www.SlaveServerConfig;
import org.pentaho.di.www.WebServer;

/** The plugin's start and stop, as the CarteStartup and CarteShutdown extension points call them. */
public class TrayCarteTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private StubTray tray;
  private LogChannelInterface log;
  private WebServer webServer;
  private final Map<String, String> env = new HashMap<>();
  private final AtomicInteger exitCode = new AtomicInteger( -1 );
  private TrayWorkerIdStore ids;

  @BeforeClass
  public static void initEncr() throws KettleException {
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  @Before
  public void setUp() throws Exception {
    tray = new StubTray();
    log = mock( LogChannelInterface.class );
    webServer = mock( WebServer.class );
    ids = new TrayWorkerIdStore( tmp.getRoot().toPath().resolve( "tray-worker-id" ) );
  }

  @After
  public void tearDown() {
    TrayCarte.stop();
    tray.close();
  }

  private SlaveServerConfig config( String trayBlock ) throws Exception {
    Path file = tmp.newFile( "carte-config-" + System.nanoTime() + ".xml" ).toPath();
    Files.write( file, ( "<slave_config><slaveserver><name>worker-01</name><hostname>worker-01.internal</hostname>"
      + "<port>8081</port></slaveserver>" + trayBlock + "</slave_config>" ).getBytes( StandardCharsets.UTF_8 ) );
    SlaveServerConfig config = new SlaveServerConfig( new SlaveServer( "worker-01", "worker-01.internal", "8081",
      null, null ) );
    config.setFilename( file.toString() );
    return config;
  }

  /** Builds the service the way production does, but quick: millisecond heartbeats and short backoff. */
  private TrayCarte.Factory quick() {
    return ( trayConfig, slaveServer ) -> new TrayRegistrationService( trayConfig,
      new WorkerSnapshot( trayConfig, slaveServer, java.util.Collections::emptyList ),
      new TrayClient( trayConfig, "test" ), Executors.newSingleThreadScheduledExecutor(),
      new Backoff( 20, 200, new Random( 1 ) ), log, TimeUnit.MILLISECONDS,
      new TrayWorkerSecretStore( tmp.getRoot().toPath().resolve( TrayWorkerSecretStore.FILE_NAME ) ) );
  }

  private void start( SlaveServerConfig config ) {
    TrayCarte.start( log, webServer, config, env, quick(), ids, exitCode::set );
  }

  @Test
  public void readsTheTrayBlockFromTheConfigFileCarteLoaded() throws Exception {
    TraySettings s = TrayCarte.readTrayBlock( config( "<tray><url>http://tray:8070</url><slots>3</slots></tray>" ) );
    assertEquals( "http://tray:8070", s.getUrl() );
    assertEquals( "3", s.getSlots() );
  }

  @Test
  public void carteStartedWithHostAndPortHasNoFileAndEmptySettings() throws Exception {
    assertTrue( TrayCarte.readTrayBlock( new SlaveServerConfig() ).isEmpty() );
    assertTrue( TrayCarte.readTrayBlock( null ).isEmpty() );
  }

  @Test
  public void withoutTrayNothingStarts() throws Exception {
    start( config( "" ) );
    assertNull( TrayCarte.running() );
    assertTrue( tray.requests.isEmpty() );
    assertFalse( "no worker id file without Tray", Files.exists( ids.getFile() ) );
  }

  @Test
  public void registersFromTheConfigFileAndDeregistersOnStop() throws Exception {
    start( config( "<tray><url>" + tray.url() + "</url><token>reg-token</token><worker_id>w1</worker_id></tray>" ) );
    assertNotNull( TrayCarte.running() );
    assertTrue( await( () -> tray.heartbeats().size() >= 1, 3000 ) );
    assertEquals( "http://worker-01.internal:8081", tray.requests.get( 0 ).body.path( "advertisedUrl" ).asText() );

    TrayCarte.stop();
    assertNull( TrayCarte.running() );
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
    TrayCarte.stop(); // a second shutdown path is harmless
    assertEquals( 1, tray.count( "DELETE", "/workers/w1" ) );
  }

  @Test
  public void theEnvironmentAloneIsEnough() throws Exception {
    env.put( TrayConfig.ENV_URL, tray.url() );
    env.put( TrayConfig.ENV_TOKEN, "reg-token" );
    env.put( TrayConfig.ENV_WORKER_ID, "pod-1" );
    start( new SlaveServerConfig( new SlaveServer( "w", "10.0.0.5", "8081", null, null ) ) );
    assertTrue( await( () -> tray.count( "POST", "/workers" ) >= 1, 3000 ) );
    assertEquals( "pod-1", tray.requests.get( 0 ).body.path( "workerId" ).asText() );
  }

  @Test
  public void anInvalidConfigIsLoggedAndCarteKeepsRunning() throws Exception {
    start( config( "<tray><url>ftp://tray</url></tray>" ) );
    assertNull( TrayCarte.running() );
    verify( log ).logError( contains( "Carte is running but is not registered with Tray" ) );
    verify( webServer, never() ).stopServer();
    assertEquals( -1, exitCode.get() );
  }

  @Test
  public void anUnreadableConfigFileIsLoggedNotThrown() throws Exception {
    SlaveServerConfig config = new SlaveServerConfig();
    config.setFilename( tmp.getRoot().toPath().resolve( "missing.xml" ).toString() );
    start( config );
    verify( log ).logError( contains( "Couldn't read the <tray> block" ) );
    assertEquals( -1, exitCode.get() );
  }

  @Test
  public void failOnErrorStopsCarteWithExitCode1() throws Exception {
    tray.onRegister = r -> new StubTray.Reply( 401, "{\"error\":\"unauthorized\"}" );
    start( config( "<tray><url>" + tray.url() + "</url><token>wrong</token><worker_id>w1</worker_id>"
      + "<fail_on_error>Y</fail_on_error></tray>" ) );
    verify( log ).logError( contains( "fail_on_error is Y" ) );
    verify( webServer ).stopServer();
    assertEquals( 1, exitCode.get() );
  }

  @Test
  public void anUnreachableTrayNeverStopsCarte() throws Exception {
    String dead = tray.url();
    tray.close();
    start( config( "<tray><url>" + dead + "</url><token>t</token><worker_id>w1</worker_id></tray>" ) );
    assertNotNull( TrayCarte.running() );
    verify( webServer, never() ).stopServer();
    assertEquals( -1, exitCode.get() );
  }

  @Test
  public void theExtensionPointsAreAnnotatedForTheRightKettleHooks() {
    org.pentaho.di.core.extension.ExtensionPoint startup =
      TrayCarteStartupExtensionPoint.class.getAnnotation( org.pentaho.di.core.extension.ExtensionPoint.class );
    org.pentaho.di.core.extension.ExtensionPoint shutdown =
      TrayCarteShutdownExtensionPoint.class.getAnnotation( org.pentaho.di.core.extension.ExtensionPoint.class );
    assertEquals( "CarteStartup", startup.extensionPointId() );
    assertEquals( "CarteShutdown", shutdown.extensionPointId() );
  }
}
