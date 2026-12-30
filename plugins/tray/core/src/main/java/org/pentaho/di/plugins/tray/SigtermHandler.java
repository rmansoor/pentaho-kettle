/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.pentaho.di.core.logging.LogChannelInterface;

import sun.misc.Signal;
import sun.misc.SignalHandler;

/**
 * On SIGTERM, does some work while Java still runs normally, and only then lets Java shut down as it would have
 * (CWDI-181). Java has no public way to do this; {@code sun.misc.Signal} is in the supported {@code jdk.unsupported}
 * module. Only standalone Carte installs it, and only with {@code shutdown_wait_seconds} set.
 */
final class SigtermHandler {

  private SigtermHandler() {
  }

  /**
   * @param beforeShutdown runs once, in its own thread; must return, or Carte never stops
   * @return false when the JVM doesn't allow it, e.g. with {@code -Xrs}; then SIGTERM works as before
   */
  static boolean install( LogChannelInterface log, Runnable beforeShutdown ) {
    return install( log, new AtomicBoolean(), beforeShutdown );
  }

  /**
   * @param begun set once a stop has begun, by this signal or another way ({@link StopFile}); a SIGTERM after that
   *              changes nothing
   */
  static boolean install( LogChannelInterface log, AtomicBoolean begun, Runnable beforeShutdown ) {
    try {
      Signal term = new Signal( "TERM" );
      AtomicBoolean received = begun;
      AtomicReference<SignalHandler> previous = new AtomicReference<>( SignalHandler.SIG_DFL );
      previous.set( Signal.handle( term, signal -> {
        // Returns at once: the JVM delivers signals here. Another SIGTERM meanwhile changes nothing.
        if ( !received.compareAndSet( false, true ) ) {
          return;
        }
        Thread t = new Thread( () -> {
          try {
            beforeShutdown.run();
          } finally {
            // Back to the handler Java had, and the same signal again: an ordinary shutdown, with its usual exit code.
            Signal.handle( term, previous.get() );
            Signal.raise( term );
          }
        }, "TrayGracefulStop" );
        t.setDaemon( false );
        t.start();
      } ) );
      if ( SignalHandler.SIG_IGN.equals( previous.get() ) ) {
        Signal.handle( term, previous.get() ); // this process was told to ignore SIGTERM; keep it that way
        return false;
      }
      return true;
    } catch ( IllegalArgumentException | LinkageError e ) {
      log.logDetailed( "Can't handle SIGTERM: " + e );
      return false;
    }
  }
}
