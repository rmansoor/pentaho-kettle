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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Start-up advice about runs sharing a worker (CWBA-1192). The runs a worker takes at the same time share its Java
 * process, its operating-system account and what it holds: its worker secret, its keys for runs of the Pentaho Server,
 * its environment and kettle.properties. For a pool that runs pipelines of different people, or with sensitive data,
 * each worker should take one run at a time ({@code slots=1}, {@code TRAY_SLOTS=1}). These lines say so in the log;
 * they change nothing.
 */
final class WorkerSharing {

  private WorkerSharing() {
  }

  /**
   * The warnings for this worker, empty when there is nothing to say.
   *
   * @param config           the resolved settings
   * @param holdsRunKeys     whether it has keys for runs of the Pentaho Server
   * @param env              its environment
   * @param kettleProperties its kettle.properties, or null when there is none
   */
  static List<String> warnings( TrayConfig config, boolean holdsRunKeys, Map<String, String> env, Properties kettleProperties ) {
    List<String> out = new ArrayList<>();
    if ( config == null || !config.isEnabled() ) {
      return out;
    }
    // Every worker in Tray holds a worker secret: set by the operator, kept from before, or issued at registration.
    if ( config.getSlots() > 1 ) {
      out.add( "This worker takes up to " + config.getSlots() + " runs at a time, and holds its worker secret"
        + ( holdsRunKeys ? " and its keys for runs of the Pentaho Server" : "" ) + ". Runs on one worker share its Java "
        + "process and account. For a pool that runs pipelines of different people or with sensitive data, give each "
        + "worker one slot: slots=1 in carte-config.xml, or TRAY_SLOTS=1" );
    }
    if ( config.isServerRunsOnly() && env != null && env.get( TrayConfig.ENV_WORKER_SECRET ) != null ) {
      out.add( "The worker secret is set in the environment (" + TrayConfig.ENV_WORKER_SECRET + "), where every run on "
        + "this worker can read it. Leave it unset and let Tray issue one; it is kept in the worker's own file" );
    }
    if ( config.isServerRunsOnly() && kettleProperties != null ) {
      List<String> names = new ArrayList<>();
      for ( String k : kettleProperties.stringPropertyNames() ) {
        if ( k.toUpperCase( Locale.ROOT ).contains( "PASSWORD" ) ) {
          names.add( k );
        }
      }
      if ( !names.isEmpty() ) {
        names.sort( null );
        out.add( "kettle.properties holds settings named like passwords (" + String.join( ", ", names ) + "), which "
          + "every run on this worker can read. Runs of the Pentaho Server get their connections from the server: keep "
          + "passwords out of this worker's kettle.properties" );
      }
    }
    return out;
  }
}
