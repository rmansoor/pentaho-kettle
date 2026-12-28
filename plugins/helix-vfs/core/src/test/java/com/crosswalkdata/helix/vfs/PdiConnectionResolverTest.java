/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsException;
import org.junit.Test;
import org.pentaho.di.connections.ConnectionManager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PdiConnectionResolverTest {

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
    assertThrows( VfsException.NotFound.class, () -> new PdiConnectionResolver( () -> m ).resolve( "nope", null ) );
  }
}
