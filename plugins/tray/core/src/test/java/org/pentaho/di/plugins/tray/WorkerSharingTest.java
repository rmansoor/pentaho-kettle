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
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.encryption.TwoWayPasswordEncoderPluginType;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.util.EnvUtil;

/** CWBA-1192: the start-up advice about runs sharing a worker. */
public class WorkerSharingTest {

  @BeforeClass
  public static void initEncr() throws Exception {
    org.pentaho.di.core.logging.KettleLogStore.init();
    PluginRegistry.addPluginType( TwoWayPasswordEncoderPluginType.getInstance() );
    PluginRegistry.init();
    Encr.init( Const.NVL( EnvUtil.getSystemProperty( Const.KETTLE_PASSWORD_ENCODER_PLUGIN ), "Kettle" ) );
  }

  static TrayConfig config( String slots, String serverRunsOnly ) throws Exception {
    TraySettings s = new TraySettings();
    s.setUrl( "https://tray.internal:8443" );
    s.setToken( "t" );
    s.setWorkerId( "w1" );
    s.setAdvertisedUrl( "https://worker-01.internal:8081" );
    s.setSlots( slots );
    s.setServerRunsOnly( serverRunsOnly );
    if ( "Y".equals( serverRunsOnly ) ) {
      s.setPentahoServers( "https://pentaho.internal:8443/pentaho/" );
    }
    return TrayConfig.resolve( Map.of(), s, new SlaveServer( "worker-01", "h", "8081", null, null ), null );
  }

  @Test
  public void aWorkerWithMoreThanOneSlotIsToldAboutSlotsOne() throws Exception {
    List<String> w = WorkerSharing.warnings( config( "4", "Y" ), true, Map.of(), null );
    assertEquals( 1, w.size() );
    assertTrue( w.get( 0 ), w.get( 0 ).startsWith( "This worker takes up to 4 runs at a time, and holds its worker secret and its keys "
      + "for runs of the Pentaho Server." ) );
    assertTrue( w.get( 0 ), w.get( 0 ).endsWith( "slots=1 in carte-config.xml, or TRAY_SLOTS=1" ) );
    assertTrue( WorkerSharing.warnings( config( "2", "N" ), false, Map.of(), null ).get( 0 ).contains( "holds its worker secret. " ) );
  }

  @Test
  public void aWorkerWithOneSlotAndNothingElseGetsNoWarning() throws Exception {
    assertEquals( List.of(), WorkerSharing.warnings( config( "1", "Y" ), true, Map.of( "PATH", "/bin" ), new Properties() ) );
    assertEquals( List.of(), WorkerSharing.warnings( TrayConfig.disabled(), true, Map.of(), null ) );
  }

  @Test
  public void aServerRunWorkerIsToldAboutASecretInTheEnvironmentAndPasswordsInKettleProperties() throws Exception {
    Properties p = new Properties();
    p.setProperty( "DB_PASSWORD", "x" );
    p.setProperty( "smtp.password", "y" );
    p.setProperty( "DB_HOST", "db" );
    List<String> w = WorkerSharing.warnings( config( "1", "Y" ), true, Map.of( TrayConfig.ENV_WORKER_SECRET, "0123456789abcdef" ), p );
    assertEquals( 2, w.size() );
    assertTrue( w.get( 0 ), w.get( 0 ).contains( "(TRAY_WORKER_SECRET)" ) && !w.get( 0 ).contains( "0123456789abcdef" ) );
    assertTrue( w.get( 1 ), w.get( 1 ).contains( "(DB_PASSWORD, smtp.password)" ) && !w.get( 1 ).contains( "DB_HOST" ) );
    // a worker for other runs isn't told: the runs it takes bring their own settings
    assertEquals( List.of(), WorkerSharing.warnings( config( "1", "N" ), false, Map.of( TrayConfig.ENV_WORKER_SECRET, "0123456789abcdef" ), p ) );
  }

  @Test
  public void eachWarningIsALogLineAndNothingIsLoggedWithoutOne() throws Exception {
    LogChannelInterface log = mock( LogChannelInterface.class );
    TrayRegistrationService.warnAboutSharing( config( "3", "N" ), false, Map.of(), null, log );
    verify( log ).logMinimal( startsWith( "WARN This worker takes up to 3 runs at a time" ) );
    LogChannelInterface quiet = mock( LogChannelInterface.class );
    TrayRegistrationService.warnAboutSharing( config( "1", "N" ), false, Map.of(), null, quiet );
    verify( quiet, never() ).logMinimal( anyString() );
  }
}
