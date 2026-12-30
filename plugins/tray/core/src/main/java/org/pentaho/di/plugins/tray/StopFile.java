/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * A stop request that works where there is no SIGTERM (CWDI-391). On Windows, {@code Process.destroy()} ends a
 * process at once, so the launcher that starts this Carte (the server's bundled worker) asks it to stop by creating
 * a file instead. When the file appears, this Carte stops as it does on SIGTERM: it finishes its running work for up
 * to {@code shutdown_wait_seconds} ({@link GracefulStop}), and then exits normally (exit code 0), so Kettle's shutdown
 * hooks and the CarteShutdown extension point run as usual.
 * <p>
 * Set with {@value #SETTING}, a path in a folder only the account running Carte may write to: whoever may create the
 * file may stop this Carte. A file already there when Carte starts is left over from an earlier stop and is removed.
 * The file and SIGTERM share one flag, so whichever comes first stops Carte and the other changes nothing.
 */
final class StopFile {

  /** The environment variable naming the stop file. */
  static final String SETTING = "TRAY_STOP_FILE";
  static final long POLL_MS = 500;

  private static final AtomicBoolean WATCHING = new AtomicBoolean();

  private StopFile() {
  }

  /**
   * Starts watching {@code file}, once per process.
   *
   * @param begun          shared with {@link SigtermHandler}: set when a stop begins
   * @param beforeShutdown the graceful part; must return
   * @param exit           ends the process, normally {@code System::exit}
   * @return false when not watching: already watching, or a left-over file can't be removed
   */
  static boolean watch( LogChannelInterface log, Path file, AtomicBoolean begun, Runnable beforeShutdown,
                        IntConsumer exit ) {
    if ( !WATCHING.compareAndSet( false, true ) ) {
      return false;
    }
    return watch( log, file, begun, beforeShutdown, exit, POLL_MS );
  }

  /** As above, without the once-per-process guard; for tests. */
  static boolean watch( LogChannelInterface log, Path file, AtomicBoolean begun, Runnable beforeShutdown,
                        IntConsumer exit, long pollMs ) {
    try {
      Files.deleteIfExists( file );
    } catch ( IOException e ) {
      log.logError( "Can't remove the old stop file " + file + " (" + e + "); this Carte doesn't watch it, so a stop "
        + "request through it ends Carte at once" );
      return false;
    }
    Thread t = new Thread( () -> {
      try {
        while ( !Files.exists( file ) ) {
          Thread.sleep( pollMs );
        }
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        Files.deleteIfExists( file );
      } catch ( IOException e ) {
        // stopping anyway; a left-over file is removed at the next start
      }
      if ( !begun.compareAndSet( false, true ) ) {
        return; // already stopping, e.g. on SIGTERM
      }
      log.logBasic( "Asked to stop (" + file.getFileName() + ")" );
      try {
        beforeShutdown.run();
      } finally {
        exit.accept( 0 );
      }
    }, "TrayStopFile" );
    t.setDaemon( true ); // never keeps Carte up by itself
    t.start();
    log.logBasic( "Watching " + file + " for a stop request" );
    return true;
  }
}
