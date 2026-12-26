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
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.Const;

/** CWDI-451: the marker the start script leaves when the worker ran out of memory, reported once as lastExit. */
public class OutOfMemoryMarkerTest {

  private static final Instant START = Instant.parse( "2026-12-08T10:01:00Z" );

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path marker( Instant at ) throws Exception {
    Path p = tmp.getRoot().toPath().resolve( "tray-worker.oom" );
    Files.write( p, new byte[ 0 ] );
    Files.setLastModifiedTime( p, FileTime.from( at ) );
    return p;
  }

  @Test
  public void noMarkerNoLastExit() {
    assertNull( new OutOfMemoryMarker( tmp.getRoot().toPath().resolve( "tray-worker.oom" ), START ).lastExit() );
  }

  @Test
  public void aMarkerFromBeforeThisProcessIsItsLastExit() throws Exception {
    Instant at = Instant.parse( "2026-12-08T10:00:20Z" );
    Map<String, Object> exit = new OutOfMemoryMarker( marker( at ), START ).lastExit();
    assertEquals( "out_of_memory", exit.get( "reason" ) );
    assertEquals( at.toString(), exit.get( "at" ) );
  }

  @Test
  public void aMarkerFromThisProcessIsNotALastExit() throws Exception {
    // The process ran out of memory and carried on (no ExitOnOutOfMemoryError): it hasn't exited yet.
    assertNull( new OutOfMemoryMarker( marker( START.plusSeconds( 30 ) ), START ).lastExit() );
  }

  @Test
  public void onceTrayTookItTheMarkerGoesButANewerOneStays() throws Exception {
    Path p = marker( Instant.parse( "2026-12-08T10:00:20Z" ) );
    OutOfMemoryMarker m = new OutOfMemoryMarker( p, START );
    m.lastExit();
    m.reported();
    assertFalse( Files.exists( p ) );
    assertNull( m.lastExit() );

    Path again = marker( Instant.parse( "2026-12-08T10:00:30Z" ) );
    OutOfMemoryMarker n = new OutOfMemoryMarker( again, START );
    n.lastExit();
    Files.setLastModifiedTime( again, FileTime.from( Instant.parse( "2026-12-08T10:00:40Z" ) ) );
    n.reported();
    assertTrue( "changed after it was read: not the one Tray took", Files.exists( again ) );
  }

  @Test
  public void reportedWithoutALastExitLeavesItAlone() throws Exception {
    Path p = marker( START.plusSeconds( 30 ) );
    OutOfMemoryMarker m = new OutOfMemoryMarker( p, START );
    m.lastExit();
    m.reported();
    assertTrue( Files.exists( p ) );
  }

  @Test
  public void theStartScriptSaysWhereElseItIsUnderKettleHome() {
    String old = System.getProperty( OutOfMemoryMarker.PROPERTY );
    try {
      System.setProperty( OutOfMemoryMarker.PROPERTY, "/opt/a b/tray.oom" );
      assertEquals( Path.of( "/opt/a b/tray.oom" ), OutOfMemoryMarker.here().path() );
      System.clearProperty( OutOfMemoryMarker.PROPERTY );
      assertEquals( Path.of( Const.getKettleDirectory(), OutOfMemoryMarker.FILE ), OutOfMemoryMarker.here().path() );
    } finally {
      if ( old != null ) {
        System.setProperty( OutOfMemoryMarker.PROPERTY, old );
      }
    }
  }
}
