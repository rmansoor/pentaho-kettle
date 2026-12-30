/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.logging.LogChannelInterface;

/** CWDI-391: the stop file. The same path with a real Carte is in {@link SigtermCarteTest}. */
public class StopFileTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private final LogChannelInterface log = mock( LogChannelInterface.class );
  private final List<String> events = new CopyOnWriteArrayList<>();

  private boolean watch( Path file, AtomicBoolean begun ) {
    return StopFile.watch( log, file, begun, () -> events.add( "finish runs" ), code -> events.add( "exit " + code ), 20 );
  }

  @Test
  public void theFileStopsGracefullyThenExitsNormally() throws Exception {
    Path file = tmp.getRoot().toPath().resolve( "worker.stop" );
    AtomicBoolean begun = new AtomicBoolean();
    assertTrue( watch( file, begun ) );
    Thread.sleep( 100 );
    assertTrue( events.isEmpty() );

    Files.write( file, new byte[ 0 ] );

    assertTrue( StubTray.await( () -> events.size() == 2, 5_000 ) );
    assertEquals( List.of( "finish runs", "exit 0" ), events );
    assertTrue( begun.get() );
    assertFalse( Files.exists( file ) );
  }

  @Test
  public void aFileLeftOverFromAnEarlierStopIsRemovedAndDoesNotStop() throws Exception {
    Path file = tmp.getRoot().toPath().resolve( "worker.stop" );
    Files.write( file, new byte[ 0 ] );

    assertTrue( watch( file, new AtomicBoolean() ) );

    assertFalse( Files.exists( file ) );
    Thread.sleep( 200 );
    assertTrue( events.isEmpty() );
  }

  @Test
  public void whenAStopHasBegunAlreadyTheFileChangesNothing() throws Exception {
    Path file = tmp.getRoot().toPath().resolve( "worker.stop" );
    AtomicBoolean begun = new AtomicBoolean( true ); // e.g. SIGTERM came first
    assertTrue( watch( file, begun ) );

    Files.write( file, new byte[ 0 ] );

    assertTrue( StubTray.await( () -> !Files.exists( file ), 5_000 ) );
    Thread.sleep( 200 );
    assertTrue( events.toString(), events.isEmpty() );
  }

  @Test
  public void theProcessExitsEvenWhenTheGracefulPartFails() throws Exception {
    Path file = tmp.getRoot().toPath().resolve( "worker.stop" );
    StopFile.watch( log, file, new AtomicBoolean(), () -> {
      throw new IllegalStateException( "made-up failure" );
    }, code -> events.add( "exit " + code ), 20 );

    Files.write( file, new byte[ 0 ] );

    assertTrue( StubTray.await( () -> events.contains( "exit 0" ), 5_000 ) );
  }
}
