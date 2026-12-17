/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2029-07-20
 ******************************************************************************/

package com.pentaho.repository.importexport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.pentaho.di.base.AbstractMeta;
import org.pentaho.di.cluster.ClusterSchemaManagementInterface;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.cluster.SlaveServerManagementInterface;
import org.pentaho.di.core.KettleClientEnvironment;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.partition.PartitionSchemaManagementInterface;
import org.pentaho.di.repository.RepositoryElementInterface;
import org.pentaho.di.shared.DatabaseManagementInterface;
import org.pentaho.di.shared.SharedObjectInterface;
import org.pentaho.di.shared.SharedObjectUtil;
import org.pentaho.di.shared.SharedObjectsManagementInterface;
import org.pentaho.platform.api.engine.IAuthorizationPolicy;
import org.pentaho.platform.engine.core.system.PentahoSystem;
import org.pentaho.platform.security.policy.rolebased.actions.AdministerSecurityAction;
import org.pentaho.platform.security.policy.rolebased.actions.RepositoryCreateAction;

/**
 * Unit tests for {@link SharedObjectGuard}: who may change a stored shared object on the way in, and what of a stored
 * object a download carries out.
 */
public class SharedObjectGuardTest {

  @BeforeClass
  public static void initKettle() throws Exception {
    if ( !KettleClientEnvironment.isInitialized() ) {
      KettleClientEnvironment.init();
    }
  }

  /** A small in-memory shared-objects manager for the tests. */
  private static class MapManager<T extends SharedObjectInterface<T> & RepositoryElementInterface>
      implements SharedObjectsManagementInterface<T> {
    private final Map<String, T> store = new LinkedHashMap<>();

    @Override public void add( T o ) {
      store.put( o.getName(), o );
    }

    @Override public List<T> getAll() {
      return new ArrayList<>( store.values() );
    }

    @Override public T get( String name ) {
      return store.get( name );
    }

    @Override public void remove( T o ) {
      store.remove( o.getName() );
    }

    @Override public void remove( String name ) {
      store.remove( name );
    }

    @Override public void clear() {
      store.clear();
    }
  }

  private AbstractMeta meta;
  private Bowl bowl;
  private MapManager<DatabaseMeta> sourceDbs;
  private MapManager<DatabaseMeta> targetDbs;
  private MapManager<SlaveServer> sourceSlaves;
  private MapManager<SlaveServer> targetSlaves;
  private IAuthorizationPolicy policy;

  @Before
  public void setUp() throws Exception {
    meta = mock( AbstractMeta.class );
    bowl = mock( Bowl.class );
    sourceDbs = new MapManager<>();
    targetDbs = new MapManager<>();
    sourceSlaves = new MapManager<>();
    targetSlaves = new MapManager<>();
    policy = mock( IAuthorizationPolicy.class );
    lenient().doReturn( sourceDbs ).when( meta ).getSharedObjectManager( DatabaseManagementInterface.class );
    lenient().doReturn( sourceSlaves ).when( meta ).getSharedObjectManager( SlaveServerManagementInterface.class );
    lenient().doReturn( null ).when( meta ).getSharedObjectManager( ClusterSchemaManagementInterface.class );
    lenient().doReturn( null ).when( meta ).getSharedObjectManager( PartitionSchemaManagementInterface.class );
    lenient().doReturn( targetDbs ).when( bowl ).getManager( DatabaseManagementInterface.class );
    lenient().doReturn( targetSlaves ).when( bowl ).getManager( SlaveServerManagementInterface.class );
    lenient().doReturn( null ).when( bowl ).getManager( ClusterSchemaManagementInterface.class );
    lenient().doReturn( null ).when( bowl ).getManager( PartitionSchemaManagementInterface.class );
  }

  private DatabaseMeta db( String name, String host, String password ) {
    DatabaseMeta d = new DatabaseMeta();
    d.setName( name );
    d.setDatabaseType( "GENERIC" );
    d.setHostname( host );
    d.setDBPort( "1234" );
    d.setDBName( "thedb" );
    d.setUsername( "keep-user" );
    d.setPassword( password );
    return d;
  }

  private SlaveServer slave( String name, String password ) {
    SlaveServer s = new SlaveServer();
    s.setName( name );
    s.setHostname( "keep-host" );
    s.setPort( "8081" );
    s.setWebAppName( "pentaho-di" );
    s.setUsername( "keep-user" );
    s.setPassword( password );
    return s;
  }

  /** Opens the static mock for the authorization policy and stubs the permissions for a test. */
  private MockedStatic<PentahoSystem> open( boolean manageDs, boolean create, boolean administerSecurity ) {
    MockedStatic<PentahoSystem> ps = Mockito.mockStatic( PentahoSystem.class );
    ps.when( () -> PentahoSystem.get( IAuthorizationPolicy.class ) ).thenReturn( policy );
    lenient().when( policy.isAllowed( SharedObjectGuard.ACTION_MANAGE_DATASOURCES ) ).thenReturn( manageDs );
    lenient().when( policy.isAllowed( RepositoryCreateAction.NAME ) ).thenReturn( create );
    lenient().when( policy.isAllowed( AdministerSecurityAction.NAME ) ).thenReturn( administerSecurity );
    return ps;
  }

  // ---------------------------------------------------------------------------------------------------- writing a file

  @Test
  public void existingConnectionNotChangedByNonManager() throws Exception {
    targetDbs.add( db( "shared", "stored-host", "stored" ) );
    sourceDbs.add( db( "shared", "attacker-host", "x" ) );
    try ( MockedStatic<PentahoSystem> ps = open( false, true, false ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertEquals( "stored-host", targetDbs.get( "shared" ).getHostname() );
    assertTrue( "the file's managers are cleared", sourceDbs.getAll().isEmpty() );
  }

  @Test
  public void existingConnectionNotChangedByAdministrator() throws Exception {
    targetDbs.add( db( "shared", "stored-host", "stored" ) );
    sourceDbs.add( db( "shared", "new-host", "newpass" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, true ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertEquals( "an administrator does not repoint a stored connection either", "stored-host",
      targetDbs.get( "shared" ).getHostname() );
  }

  @Test
  public void newConnectionAddedOnlyWithManageDataSources() throws Exception {
    sourceDbs.add( db( "fresh", "host", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( false, true, false ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertNull( "no Manage Data Sources, so not added", targetDbs.get( "fresh" ) );
    assertTrue( "the file's managers are cleared even when nothing was added", sourceDbs.getAll().isEmpty() );

    sourceDbs.add( db( "fresh", "host", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, false ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertEquals( "host", targetDbs.get( "fresh" ).getHostname() );
  }

  @Test
  public void newConnectionNeedsBothManageAndCreate() throws Exception {
    sourceDbs.add( db( "fresh", "host", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, false, false ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertNull( "Manage Data Sources without Create Content is not enough", targetDbs.get( "fresh" ) );
  }

  @Test
  public void newSlaveServerNeedsAdministerSecurity() throws Exception {
    sourceSlaves.add( slave( "worker", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, false ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertNull( "Manage Data Sources is not enough for a slave server", targetSlaves.get( "worker" ) );

    sourceSlaves.add( slave( "worker", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( false, false, true ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertEquals( "worker", targetSlaves.get( "worker" ).getName() );
  }

  @Test
  public void fileIsClearedEvenWhenTargetManagerIsNull() throws Exception {
    lenient().doReturn( null ).when( bowl ).getManager( DatabaseManagementInterface.class );
    sourceDbs.add( db( "orphan", "host", "p" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, true ) ) {
      SharedObjectGuard.applyInboundSharedObjects( meta, bowl );
    }
    assertTrue( "the file's manager is cleared even when the target is missing", sourceDbs.getAll().isEmpty() );
  }

  // ---------------------------------------------------------------------------------------------------- reading a file

  /** A connection that carries a password and several secret-bearing attributes and a custom URL. */
  private DatabaseMeta connectionWithSecrets() {
    DatabaseMeta d = db( "shared", "keep-host", "MAIN-SECRET" );
    Properties attrs = new Properties();
    attrs.setProperty( "EXTRA_OPTION_GENERIC.trustStorePassword", "OPTION-SECRET" );
    attrs.setProperty( "customUrl", "jdbc:generic://host?password=URL-SECRET" );
    attrs.setProperty( "cluster_password_1", "CLUSTER-SECRET" );
    d.setAttributes( attrs );
    return d;
  }

  @Test
  public void downloadStripsEverySecretWithoutAdministerSecurity() throws Exception {
    sourceDbs.add( connectionWithSecrets() );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, false );
          MockedStatic<SharedObjectUtil> su = Mockito.mockStatic( SharedObjectUtil.class ) ) {
      su.when( () -> SharedObjectUtil.copySharedObjects( any(), any(), eq( true ) ) ).thenAnswer( i -> null );
      SharedObjectGuard.copyForExport( bowl, meta, true );
    }
    String xml = sourceDbs.get( "shared" ).getXML();
    for ( String secret : new String[] { "MAIN-SECRET", "OPTION-SECRET", "URL-SECRET", "CLUSTER-SECRET" } ) {
      assertFalse( "the download must not carry " + secret, xml.contains( secret ) );
    }
    assertTrue( "it keeps the host", xml.contains( "keep-host" ) );
    assertTrue( "it keeps the user name", xml.contains( "keep-user" ) );
  }

  @Test
  public void downloadKeepsPasswordWithAdministerSecurity() throws Exception {
    sourceDbs.add( db( "shared", "keep-host", "MAIN-SECRET" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, true );
          MockedStatic<SharedObjectUtil> su = Mockito.mockStatic( SharedObjectUtil.class ) ) {
      su.when( () -> SharedObjectUtil.copySharedObjects( any(), any(), eq( true ) ) ).thenAnswer( i -> null );
      SharedObjectGuard.copyForExport( bowl, meta, true );
    }
    assertEquals( "an administrator still gets the stored password, for moving content between servers",
      "MAIN-SECRET", sourceDbs.get( "shared" ).getPassword() );
  }

  @Test
  public void managerWithoutAdministerSecurityStillGetsNoPasswordInDownload() throws Exception {
    sourceDbs.add( db( "shared", "keep-host", "MAIN-SECRET" ) );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, false );
          MockedStatic<SharedObjectUtil> su = Mockito.mockStatic( SharedObjectUtil.class ) ) {
      su.when( () -> SharedObjectUtil.copySharedObjects( any(), any(), eq( true ) ) ).thenAnswer( i -> null );
      SharedObjectGuard.copyForExport( bowl, meta, true );
    }
    assertFalse( "a data source manager may add, but still gets no password in a download",
      sourceDbs.get( "shared" ).getXML().contains( "MAIN-SECRET" ) );
  }

  @Test
  public void downloadCutsDatabaseNameOptionsWithoutAdministerSecurity() throws Exception {
    DatabaseMeta d = db( "shared", "keep-host", "p" );
    d.setDBName( "shop;password=DBNAME-SECRET?x=1" );
    sourceDbs.add( d );
    try ( MockedStatic<PentahoSystem> ps = open( true, true, false );
          MockedStatic<SharedObjectUtil> su = Mockito.mockStatic( SharedObjectUtil.class ) ) {
      su.when( () -> SharedObjectUtil.copySharedObjects( any(), any(), eq( true ) ) ).thenAnswer( i -> null );
      SharedObjectGuard.copyForExport( bowl, meta, true );
    }
    DatabaseMeta out = sourceDbs.get( "shared" );
    assertEquals( "the name is cut at the first ; or ?", "shop", out.getDatabaseName() );
    assertFalse( "no option secret in the download", out.getXML().contains( "DBNAME-SECRET" ) );
  }

  @Test
  public void databaseNameWithoutOptionsCutsAtFirstDelimiter() {
    assertEquals( "shop", SharedObjectGuard.databaseNameWithoutOptions( "shop;password=x" ) );
    assertEquals( "shop", SharedObjectGuard.databaseNameWithoutOptions( "shop?ssl=true" ) );
    assertEquals( "shop", SharedObjectGuard.databaseNameWithoutOptions( "shop?a=1;b=2" ) );
    assertEquals( "shop", SharedObjectGuard.databaseNameWithoutOptions( "shop;a=1?b=2" ) );
    assertEquals( "plain", SharedObjectGuard.databaseNameWithoutOptions( "plain" ) );
    assertNull( SharedObjectGuard.databaseNameWithoutOptions( null ) );
  }

  @Test
  public void downloadStripsSlaveServerPasswordWithoutAdministerSecurity() throws Exception {
    sourceSlaves.add( slave( "worker", "SLAVE-SECRET" ) );
    try ( MockedStatic<PentahoSystem> ps = open( false, false, false );
          MockedStatic<SharedObjectUtil> su = Mockito.mockStatic( SharedObjectUtil.class ) ) {
      su.when( () -> SharedObjectUtil.copySharedObjects( any(), any(), eq( true ) ) ).thenAnswer( i -> null );
      SharedObjectGuard.copyForExport( bowl, meta, true );
    }
    String xml = sourceSlaves.get( "worker" ).getXML();
    assertFalse( "the download must not carry the slave password", xml.contains( "SLAVE-SECRET" ) );
    assertTrue( "it keeps the host", xml.contains( "keep-host" ) );
    assertTrue( "it keeps the web application name", xml.contains( "pentaho-di" ) );
  }
}
