/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/
package org.pentaho.di.plugins.helixvfs;

import io.github.rmansoor.vfs.local.LocalProvider;
import io.github.rmansoor.vfs.s3.S3Provider;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.di.plugins.helixvfs.server.FakeConnectionService;
import org.pentaho.di.plugins.helixvfs.server.ServerModeForTests;
import org.pentaho.platform.api.vfs.VfsAccess;
import org.pentaho.platform.engine.core.system.PentahoSessionHolder;
import org.pentaho.platform.api.engine.IPentahoSession;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * CWBA-395 (b): PDI inside a Helix server. vfsc:// connections are the server's VFS connections, used as the user the
 * run is for (the session on the run's thread), with the server's permissions on every call; PDI's metastore is not
 * used. The server's service is a fake here (FakeConnectionService); the real one is checked on a live server.
 */
public class ServerTransformationTest {

  private static final byte[] CSV = "name,amount\nalpha,1\nbeta,22\ngamma,333\n".getBytes( StandardCharsets.UTF_8 );
  /** One service for the class: commons-vfs2 keeps each user's file system, and its client, between tests. */
  private static final FakeConnectionService SERVICE = new FakeConnectionService();
  private static final String SALES = SERVICE.add( "Sales" );
  private static ConnectionManager connections;

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  @BeforeClass
  public static void startPdiInAServer() throws Exception {
    connections = Pipelines.start();
  }

  @AfterClass
  public static void stop() {
    ServerModeForTests.desktop();
  }

  @Before
  public void serverStarted() throws Exception {
    SERVICE.stores.get( SALES ).clear();
    SERVICE.stores.get( SALES ).put( "in/orders.csv", CSV );
    SERVICE.shares.get( SALES ).clear();
    SERVICE.share( SALES, "writer", VfsAccess.READ, VfsAccess.WRITE );
    SERVICE.share( SALES, "reader", VfsAccess.READ );
    SERVICE.calls.clear();
    ServerModeForTests.started( SERVICE );
  }

  @After
  public void serverStopped() throws Exception {
    PentahoSessionHolder.removeSession();
    ServerModeForTests.desktop();
  }

  private static void signIn( String user ) {
    IPentahoSession session = org.mockito.Mockito.mock( IPentahoSession.class );
    org.mockito.Mockito.when( session.getName() ).thenReturn( user );
    PentahoSessionHolder.setSession( session );
  }

  private static Pipelines.Run copy( String out ) {
    return Pipelines.run( Pipelines.copyCsv( "vfsc://Sales/in/orders.csv", "vfsc://Sales/" + out ) );
  }

  @Test
  public void aUserWhoMayWriteCopiesIntoANewFolderAsThemself() {
    signIn( "writer" );
    Pipelines.Run run = copy( "out/2026/copy.csv" );
    assertFalse( run.log, run.failed );
    // PDI's text output ends its lines as the platform it runs on does
    assertEquals( new String( CSV, StandardCharsets.UTF_8 ),
      new String( SERVICE.stores.get( SALES ).get( "out/2026/copy.csv" ), StandardCharsets.UTF_8 ).replace( "\r\n", "\n" ) );
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.stream().allMatch( c -> c.startsWith( "writer " ) ) );
  }

  @Test
  public void aUserWhoMayOnlyReadCannotWrite() {
    signIn( "reader" );
    Pipelines.Run run = copy( "out/reader.csv" );
    assertTrue( run.failed );
    assertTrue( run.log, run.log.contains( "You may not" ) );
    assertNull( SERVICE.stores.get( SALES ).get( "out/reader.csv" ) );
  }

  @Test
  public void aUserTheConnectionIsNotSharedWithDoesNotSeeIt() {
    signIn( "stranger" );
    Pipelines.Run run = copy( "out/stranger.csv" );
    assertTrue( run.failed );
    assertTrue( run.log, run.log.contains( "no cloud storage connection with this name that you may use" ) );
  }

  @Test
  public void aRunWithoutASignedInUserIsRefused() {
    Pipelines.Run run = copy( "out/nobody.csv" );
    assertTrue( run.failed );
    assertTrue( run.log, run.log.contains( "need a signed-in user" ) );
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.isEmpty() );
  }

  @Test
  public void aRemovedShareStopsTheNextRun() {
    signIn( "writer" );
    assertFalse( copy( "out/first.csv" ).failed );
    SERVICE.unshare( SALES, "writer" );
    Pipelines.Run run = copy( "out/second.csv" );
    assertTrue( run.failed );
    assertNull( SERVICE.stores.get( SALES ).get( "out/second.csv" ) );
  }

  @Test
  public void theMetastoresConnectionsAreNotUsedOnTheServer() throws Exception {
    Path root = tmp.newFolder( "desktop" ).toPath().toRealPath();
    StorageTypes.use( new LocalProvider( List.of( root ) ), new S3Provider() );
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( "desktop-only" );
    d.setStorageType( LocalProvider.TYPE );
    d.setContainer( root.toString() );
    connections.save( d );
    java.nio.file.Files.createDirectories( root.resolve( "in" ) );
    java.nio.file.Files.write( root.resolve( "in/orders.csv" ), CSV );
    signIn( "writer" );
    Pipelines.Run run = Pipelines.run( Pipelines.copyCsv( "vfsc://desktop-only/in/orders.csv", "vfsc://desktop-only/out.csv" ) );
    assertTrue( run.failed );
    assertFalse( java.nio.file.Files.exists( root.resolve( "out.csv" ) ) );
  }

  @Test
  public void eachUserGetsAFileSystemOfTheirOwn() throws Exception {
    signIn( "writer" );
    org.apache.commons.vfs2.FileObject asWriter = org.pentaho.di.core.vfs.KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders.csv" );
    assertTrue( asWriter.exists() );
    signIn( "reader" );
    org.apache.commons.vfs2.FileObject asReader = org.pentaho.di.core.vfs.KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders.csv" );
    assertTrue( asReader.exists() );
    assertTrue( "nothing one user's file system learned is shown to another", asWriter.getFileSystem() != asReader.getFileSystem() );
    signIn( "stranger" );
    try {
      org.pentaho.di.core.vfs.KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders.csv" ).exists();
      org.junit.Assert.fail( "a stranger reached the connection" );
    } catch ( org.apache.commons.vfs2.FileSystemException expected ) {
      // reported as absent
    }
  }

  @Test
  public void stepsWithVariablesOfTheirOwnShareOneFileSystem() throws Exception {
    // Kettle gives vfsc the caller's variables (kettle #19); each step and the transformation have their own. A folder
    // made through one must be known to the others, or writing into a new folder fails ("Parent directory ... does
    // not exist"), so the variables are not part of what keys the file system.
    signIn( "writer" );
    org.apache.commons.vfs2.FileObject made = org.pentaho.di.core.vfs.KettleVFS.getInstance()
      .getFileObject( "vfsc://Sales/made/x.csv", new org.pentaho.di.core.variables.Variables() ).getParent();
    made.createFolder();
    org.apache.commons.vfs2.FileObject seen = org.pentaho.di.core.vfs.KettleVFS.getInstance()
      .getFileObject( "vfsc://Sales/made/x.csv", new org.pentaho.di.core.variables.Variables() ).getParent();
    assertTrue( made.getFileSystem() == seen.getFileSystem() );
    assertTrue( seen.exists() );
  }
}
