/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsException;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;
import org.pentaho.metastore.api.IMetaStore;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PdiConnectionResolverTest {

  private final IMetaStore store = mock( IMetaStore.class );
  private final AtomicLong now = new AtomicLong( 1_000_000L );

  private PdiConnectionResolver resolver( ConnectionManager m ) {
    return new PdiConnectionResolver( () -> m, () -> store, now::get );
  }

  private static CloudStorageDetails s3( String name ) {
    CloudStorageDetails d = new CloudStorageDetails();
    d.setName( name );
    d.setStorageType( "s3" );
    d.setContainer( "bucket" );
    d.setAuthMethod( "keys" );
    d.settingsMap( Map.of( "accessKey", "kettle", "endpoint", "http://minio:9000", "pathStyleAccess", "true",
      "region", "us-east-1" ) );
    d.secretsMap( Map.of( "secretKey", "${LATE_SECRET}" ) );
    return d;
  }

  @Test
  public void aPdiWithoutAMetastoreSaysSoInsteadOfFailingWithAnNpe() {
    ConnectionManager m = mock( ConnectionManager.class );
    when( m.getConnectionDetails( anyString(), anyString() ) ).thenThrow( new NullPointerException( "/home/x/.pentaho" ) );
    VfsException e = assertThrows( VfsException.Unavailable.class, () -> new PdiConnectionResolver( () -> m ).resolve( "s3", null ) );
    assertEquals( "PDI couldn't read its saved connections (NullPointerException). Check that PDI's metastore locator "
      + "plugin is installed.", e.getMessage() );
  }

  @Test
  public void anUnknownNameIsNotFound() {
    ConnectionManager m = mock( ConnectionManager.class );
    VfsException e = assertThrows( VfsException.NotFound.class, () -> resolver( m ).resolve( "nope", null ) );
    assertEquals( "There is no cloud storage connection with this name.", e.getMessage() );
  }

  @Test
  public void aConnectionTheManagerDoesNotKnowYetIsReadFromTheStoreAndKept() throws Exception {
    // the manager read its names before the connection was saved (a Carte or Tray worker that runs for days)
    ConnectionManager m = mock( ConnectionManager.class );
    when( m.getConnectionDetails( eq( CloudStorageDetails.TYPE ), anyString() ) ).thenReturn( null );
    CloudStorageDetails late = s3( "late" );
    when( m.getConnectionDetails( store, CloudStorageDetails.TYPE, "late" ) ).thenReturn( late );
    PdiConnectionResolver r = resolver( m );

    assertSame( late, r.find( "late" ) );
    assertSame( late, r.find( "late" ) );
    verify( m, times( 1 ) ).getConnectionDetails( store, CloudStorageDetails.TYPE, "late" );
  }

  @Test
  public void aWrongNameReadsTheStoreOnceInAWhileNotOnEveryRow() throws Exception {
    ConnectionManager m = mock( ConnectionManager.class );
    PdiConnectionResolver r = resolver( m );
    for ( int row = 0; row < 1000; row++ ) {
      VfsException e = assertThrows( VfsException.NotFound.class, () -> r.resolve( "wrong", null ) );
      assertEquals( "There is no cloud storage connection with this name.", e.getMessage() );
    }
    verify( m, times( 1 ) ).getConnectionDetails( any( IMetaStore.class ), eq( CloudStorageDetails.TYPE ), eq( "wrong" ) );

    // saved meanwhile: found once the short negative cache has run out
    CloudStorageDetails saved = s3( "wrong" );
    when( m.getConnectionDetails( store, CloudStorageDetails.TYPE, "wrong" ) ).thenReturn( saved );
    assertThrows( VfsException.NotFound.class, () -> r.resolve( "wrong", null ) );
    now.addAndGet( PdiConnectionResolver.UNKNOWN_FOR_MS + 1 );
    assertSame( saved, r.find( "wrong" ) );
  }

  @Test
  public void theManagersOwnCopyWins() throws Exception {
    // a connection edited in this PDI (Spoon's dialog) is in the manager; the store is not read for it
    ConnectionManager m = mock( ConnectionManager.class );
    CloudStorageDetails known = s3( "known" );
    when( m.getConnectionDetails( CloudStorageDetails.TYPE, "known" ) ).thenReturn( known );
    assertSame( known, resolver( m ).find( "known" ) );
    verify( m, times( 0 ) ).getConnectionDetails( any( IMetaStore.class ), anyString(), anyString() );
  }

  @Test
  public void noStoreMeansNotFound() {
    ConnectionManager m = mock( ConnectionManager.class );
    PdiConnectionResolver r = new PdiConnectionResolver( () -> m, () -> null, now::get );
    assertThrows( VfsException.NotFound.class, () -> r.resolve( "late", null ) );
  }

  @Test
  public void aStoreThatFailsToReadSaysSo() {
    ConnectionManager m = mock( ConnectionManager.class );
    when( m.getConnectionDetails( store, CloudStorageDetails.TYPE, "late" ) )
      .thenThrow( new IllegalStateException( "/home/x/.pentaho/metastore" ) );
    VfsException e = assertThrows( VfsException.Unavailable.class, () -> resolver( m ).resolve( "late", null ) );
    assertEquals( "PDI couldn't read its saved connections (IllegalStateException). Check that PDI's metastore locator "
      + "plugin is installed.", e.getMessage() );
  }
}
