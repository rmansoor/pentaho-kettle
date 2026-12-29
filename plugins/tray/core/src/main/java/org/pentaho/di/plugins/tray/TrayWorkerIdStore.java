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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.LogChannel;

/**
 * Keeps a generated worker id in a file, so a Carte that restarts on the same machine re-registers as the same worker
 * and keeps its history in Tray. Kubernetes sets {@code TRAY_WORKER_ID} to the pod name instead and never reaches this.
 */
public class TrayWorkerIdStore {

  public static final String FILE_NAME = "tray-worker-id";

  private final Path file;

  public TrayWorkerIdStore( Path file ) {
    this.file = file;
  }

  /** {@code $KETTLE_HOME/.kettle/tray-worker-id}. */
  public static TrayWorkerIdStore inKettleHome() {
    return new TrayWorkerIdStore( Paths.get( Const.getKettleDirectory(), FILE_NAME ) );
  }

  public Path getFile() {
    return file;
  }

  /**
   * The stored id, or a new {@code carte-<uuid>} written to the file. If the file can't be read or written, the id is
   * still returned and used for this run, and a warning says the worker will look new after a restart.
   */
  public synchronized String getOrCreate() {
    try {
      if ( Files.isRegularFile( file ) ) {
        String stored = new String( Files.readAllBytes( file ), StandardCharsets.UTF_8 ).trim();
        if ( TrayConfig.WORKER_ID.matcher( stored ).matches() ) {
          return stored;
        }
        warn( "Ignoring the invalid Tray worker id in " + file + "; generating a new one" );
      }
    } catch ( IOException e ) {
      warn( "Couldn't read the Tray worker id from " + file + ": " + e.getMessage() );
    }

    String id = "carte-" + UUID.randomUUID();
    try {
      Path parent = file.getParent();
      if ( parent != null ) {
        Files.createDirectories( parent );
      }
      Files.write( file, ( id + System.lineSeparator() ).getBytes( StandardCharsets.UTF_8 ) );
    } catch ( IOException e ) {
      warn( "Couldn't save the Tray worker id to " + file + " (" + e.getMessage()
        + "); this Carte will register as a new worker after a restart. Set " + TrayConfig.ENV_WORKER_ID
        + " or <worker_id> to keep a stable id." );
    }
    return id;
  }

  /** Logs to Kettle's log, or to stderr when the log store isn't set up yet, so logging can't stop registration. */
  private static void warn( String message ) {
    try {
      LogChannel.GENERAL.logError( message );
    } catch ( RuntimeException e ) {
      System.err.println( message );
    }
  }
}
