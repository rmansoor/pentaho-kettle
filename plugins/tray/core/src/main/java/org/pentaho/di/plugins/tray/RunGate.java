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

/**
 * Lets Tray start runs on this Carte until it begins to stop (CWDI-181). A start takes a moment: the file is loaded
 * first, and the run only shows as running afterwards. So starts under way are counted, and none slips past the check
 * for running work.
 */
final class RunGate {

  private static int starting;
  private static boolean closed;

  private RunGate() {
  }

  /** True when a run may start now; then {@link #leave()} must follow once it has started or failed. */
  static synchronized boolean enter() {
    if ( closed ) {
      return false;
    }
    starting++;
    return true;
  }

  static synchronized void leave() {
    starting--;
  }

  /** No run starts for Tray from now on. */
  static synchronized void close() {
    closed = true;
  }

  /** Runs being started for Tray right now. */
  static synchronized int starting() {
    return starting;
  }

  /** For tests: Carte itself only ever closes it once. */
  static synchronized void reset() {
    closed = false;
    starting = 0;
  }
}
