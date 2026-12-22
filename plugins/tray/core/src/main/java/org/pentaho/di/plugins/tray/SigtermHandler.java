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
    try {
      Signal term = new Signal( "TERM" );
      AtomicBoolean received = new AtomicBoolean();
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
