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

import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemException;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.KettleVFS;
import org.pentaho.di.plugins.helixvfs.grant.FakeGrantServer;
import org.pentaho.di.plugins.helixvfs.grant.RunGrants;
import org.pentaho.di.plugins.helixvfs.server.FakeConnectionService;
import org.pentaho.di.plugins.helixvfs.server.ServerModeForTests;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.platform.api.vfs.VfsAccess;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CWBA-741: a run on a Tray or Carte worker, outside the server. Its vfsc:// connections are the server's, reached
 * through the server with the run's VFS grant (the variables HELIX_RUN_GRANT_VFS, HELIX_SERVER_URL, HELIX_RUN_ID), as
 * the run's owner; no storage secret reaches the worker. The server is a fake on a real port (FakeGrantServer), over
 * the same fake connection service as the server-side tests.
 */
public class WorkerTransformationTest {

  private static final byte[] CSV = "name,amount\nalpha,1\nbeta,22\ngamma,333\n".getBytes( StandardCharsets.UTF_8 );
  private static final FakeConnectionService SERVICE = new FakeConnectionService();
  private static final String SALES = SERVICE.add( "Sales" );
  private static final String OTHER = SERVICE.add( "Other" );
  private static FakeGrantServer server;

  @BeforeClass
  public static void start() throws Exception {
    Pipelines.start();
    ServerModeForTests.desktop();
    server = new FakeGrantServer( SERVICE );
  }

  @AfterClass
  public static void stop() {
    server.close();
  }

  @Before
  public void reset() {
    for ( String id : new String[] { SALES, OTHER } ) {
      SERVICE.stores.get( id ).clear();
      SERVICE.shares.get( id ).clear();
    }
    SERVICE.stores.get( SALES ).put( "in/orders.csv", CSV );
    SERVICE.share( SALES, "alice", VfsAccess.READ, VfsAccess.WRITE );
    SERVICE.share( SALES, "reader", VfsAccess.READ );
    SERVICE.share( SALES, "bob", VfsAccess.READ, VfsAccess.WRITE );
    SERVICE.share( OTHER, "alice", VfsAccess.READ );
    SERVICE.calls.clear();
    server.calls.clear();
    server.serverOnly.clear();
    FakeGrantServer.forgetAllRuns();
  }

  @After
  public void notOnAServer() {
    ServerModeForTests.desktop();
  }

  /** CSV from vfsc://Sales/in/orders.csv to vfsc://Sales/out, as a worker run with these grant variables. */
  private static Pipelines.Run copy( String run, String grant, String out ) {
    TransMeta t = Pipelines.copyCsv( "vfsc://Sales/in/orders.csv", "vfsc://Sales/" + out );
    // a name of its own, so that its log is its own (Kettle reuses a log channel for a transformation of the same name)
    t.setName( "copy " + run );
    if ( grant != null ) {
      t.setVariable( RunGrants.VAR_RUN, run );
      t.setVariable( RunGrants.VAR_SERVER, server.url() );
      t.setVariable( RunGrants.VAR_GRANT, grant );
    }
    return Pipelines.run( t );
  }

  private static String run() {
    return "run-" + UUID.randomUUID();
  }

  @Test
  public void aWorkerRunReadsAndWritesTheServersConnectionAsItsOwner() {
    String run = run();
    Pipelines.Run r = copy( run, server.mint( "alice", "Sales" ), "out/copy.csv" );
    assertFalse( r.log, r.failed );
    assertEquals( new String( CSV, StandardCharsets.UTF_8 ),
      new String( SERVICE.stores.get( SALES ).get( "out/copy.csv" ), StandardCharsets.UTF_8 ).replace( "\r\n", "\n" ) );
    // every storage call is the owner's, and the grant was bound once
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.stream().allMatch( c -> c.startsWith( "alice " ) ) );
    assertEquals( server.calls.toString(), 1, server.calls.stream().filter( c -> c.equals( "POST bind" ) ).count() );
    assertTrue( server.calls.toString(), server.calls.contains( "GET read" ) && server.calls.contains( "PUT write" ) );
    // the run's grant client, and its file systems, are dropped when the run ends
    assertEquals( 0, RunGrants.size() );
  }

  @Test
  public void aGrantIsUsedUpByItsRun() {
    String grant = server.mint( "alice", "Sales" );
    assertFalse( copy( run(), grant, "out/first.csv" ).failed );
    // the same grant in another run (copied out of the first one's variables) is refused at bind
    Pipelines.Run again = copy( run(), grant, "out/second.csv" );
    assertTrue( again.failed );
    assertTrue( again.log, again.log.contains( "no longer valid" ) );
    assertNull( SERVICE.stores.get( SALES ).get( "out/second.csv" ) );
  }

  @Test
  public void theOwnersRightsApply() {
    Pipelines.Run r = copy( run(), server.mint( "reader", "Sales" ), "out/reader.csv" );
    assertTrue( r.failed );
    assertTrue( r.log, r.log.contains( "You may not" ) );
    assertNull( SERVICE.stores.get( SALES ).get( "out/reader.csv" ) );
  }

  @Test
  public void aConnectionOutsideTheGrantIsRefused() {
    Pipelines.Run r = copy( run(), server.mint( "alice", "Other" ), "out/x.csv" );
    assertTrue( r.failed );
    assertTrue( r.log, r.log.contains( "doesn't cover that connection" ) );
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.isEmpty() );
  }

  @Test
  public void aConnectionKeptOnTheServerIsRefusedOnWorkers() {
    server.serverOnly.add( "Sales" );
    Pipelines.Run r = copy( run(), server.mint( "alice", "Sales" ), "out/x.csv" );
    assertTrue( r.failed );
    assertTrue( r.log, r.log.contains( "kept on the server only" ) );
  }

  @Test
  public void anotherKindOfGrantIsNotAVfsGrant() {
    Pipelines.Run r = copy( run(), server.mintOtherKind( "alice", "Sales" ), "out/x.csv" );
    assertTrue( r.failed );
    assertTrue( r.log, r.log.contains( "doesn't cover VFS connections" ) );
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.isEmpty() );
  }

  @Test
  public void aRunWithoutAGrantNeverCallsTheServer() {
    // a plain Carte run: vfsc:// is the connections saved on the worker, of which there is no "Sales"
    Pipelines.Run r = copy( run(), null, "out/x.csv" );
    assertTrue( r.failed );
    assertTrue( server.calls.toString(), server.calls.isEmpty() );
  }

  @Test
  public void aServerRestartEndsTheGrant() throws Exception {
    String run = run();
    Variables v = new Variables();
    v.setVariable( RunGrants.VAR_RUN, run );
    v.setVariable( RunGrants.VAR_SERVER, server.url() );
    v.setVariable( RunGrants.VAR_GRANT, server.mint( "alice", "Sales" ) );
    FileObject f = KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders.csv", v );
    assertTrue( f.exists() );
    server.restart();
    try {
      KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders2.csv", v ).exists();
      fail( "a grant outlived the server's restart" );
    } catch ( FileSystemException expected ) {
      Throwable t = expected;
      StringBuilder all = new StringBuilder();
      for ( ; t != null; t = t.getCause() ) {
        all.append( t.getMessage() ).append( '\n' );
      }
      assertTrue( all.toString(), all.toString().contains( "no longer valid" ) );
    }
  }

  /** Every storage call made for a file of one owner's (its name starts with the owner) was made as that owner. */
  private static void eachOwnersFilesOnlyByThem( String... owners ) {
    for ( String call : SERVICE.calls ) {
      String[] p = call.split( " ", 3 );
      for ( String o : owners ) {
        if ( p.length == 3 && p[ 2 ].startsWith( "out/" + o + "-" ) ) {
          assertEquals( call, o, p[ 0 ] );
        }
      }
    }
  }

  @Test
  public void twoOwnersBackToBackNeverUseTheOthersGrant() {
    // the same run id twice, as a worker could see after a restart of Tray: the grant still tells the runs apart
    String run = run();
    Pipelines.Run a = copy( run, server.mint( "alice", "Sales" ), "out/alice-1.csv" );
    Pipelines.Run b = copy( run, server.mint( "bob", "Sales" ), "out/bob-1.csv" );
    Pipelines.Run c = copy( run(), server.mint( "reader", "Sales" ), "out/reader-1.csv" );
    assertFalse( a.log, a.failed );
    assertFalse( b.log, b.failed );
    // the reader's run is refused, though alice's and bob's runs wrote there just before
    assertTrue( c.failed );
    assertNull( SERVICE.stores.get( SALES ).get( "out/reader-1.csv" ) );
    eachOwnersFilesOnlyByThem( "alice", "bob", "reader" );
    assertEquals( 3, server.calls.stream().filter( x -> x.equals( "POST bind" ) ).count() );
    assertEquals( 0, RunGrants.size() );
  }

  @Test
  public void ownersRunningAtTheSameTimeNeverUseTheOthersGrant() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool( 6 );
    try {
      List<Callable<Pipelines.Run>> runs = new ArrayList<>();
      for ( int i = 0; i < 4; i++ ) {
        for ( String owner : new String[] { "alice", "bob", "reader" } ) {
          String out = "out/" + owner + "-" + i + ".csv";
          runs.add( () -> copy( run(), server.mint( owner, "Sales" ), out ) );
        }
      }
      List<Future<Pipelines.Run>> done = pool.invokeAll( runs );
      for ( int i = 0; i < done.size(); i++ ) {
        Pipelines.Run r = done.get( i ).get();
        boolean reader = i % 3 == 2;
        assertEquals( r.log, reader, r.failed );
      }
    } finally {
      pool.shutdownNow();
    }
    for ( int i = 0; i < 4; i++ ) {
      assertTrue( SERVICE.stores.get( SALES ).containsKey( "out/alice-" + i + ".csv" ) );
      assertTrue( SERVICE.stores.get( SALES ).containsKey( "out/bob-" + i + ".csv" ) );
      assertNull( SERVICE.stores.get( SALES ).get( "out/reader-" + i + ".csv" ) );
    }
    eachOwnersFilesOnlyByThem( "alice", "bob", "reader" );
    assertEquals( 12, server.calls.stream().filter( x -> x.equals( "POST bind" ) ).count() );
    assertEquals( 0, RunGrants.size() );
  }

  @Test
  public void oneFileSystemPerRunAndGrantNotPerStep() throws Exception {
    String run = run();
    String grant = server.mint( "alice", "Sales" );
    Variables step1 = grantVariables( run, grant );
    Variables step2 = grantVariables( run, grant );
    FileObject made = KettleVFS.getInstance().getFileObject( "vfsc://Sales/made/x.csv", step1 ).getParent();
    made.createFolder();
    FileObject seen = KettleVFS.getInstance().getFileObject( "vfsc://Sales/made/x.csv", step2 ).getParent();
    assertTrue( "the steps of one run share its file system", made.getFileSystem() == seen.getFileSystem() );
    assertTrue( seen.exists() );
    // another owner's run, though its id is the same: a file system of its own, never this one
    FileObject other = KettleVFS.getInstance().getFileObject( "vfsc://Sales/in/orders.csv",
      grantVariables( run, server.mint( "bob", "Sales" ) ) );
    assertTrue( other.exists() );
    assertFalse( other.getFileSystem() == made.getFileSystem() );
    assertTrue( SERVICE.calls.toString(), SERVICE.calls.contains( "bob stat in/orders.csv" ) );
    // the run's end drops both owners' clients and file systems
    assertEquals( 2, RunGrants.size() );
    FakeGrantServer.endRun( run );
    assertEquals( 0, RunGrants.size() );
  }

  private static Variables grantVariables( String run, String grant ) {
    Variables v = new Variables();
    v.setVariable( RunGrants.VAR_RUN, run );
    v.setVariable( RunGrants.VAR_SERVER, server.url() );
    v.setVariable( RunGrants.VAR_GRANT, grant );
    return v;
  }
}
