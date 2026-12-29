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
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.pentaho.di.core.Const;

/**
 * CWDI-451. When the worker's Java process runs out of memory, the start script's {@code -XX:OnOutOfMemoryError}
 * leaves an empty file; its time is when it happened. The next process reports it to Tray once, as {@code lastExit},
 * so the runs Tray lost then say why. The script passes the file's place as {@code -Dtray.oom.marker}; without it
 * the file is {@value #FILE} in the Kettle directory.
 */
final class OutOfMemoryMarker {

  static final String PROPERTY = "tray.oom.marker";
  static final String FILE = "tray-worker.oom";

  private final Path path;
  private final Instant processStart;
  /** The marker time last put in a registration; null when none was. */
  private volatile Instant offered;

  OutOfMemoryMarker( Path path, Instant processStart ) {
    this.path = path;
    this.processStart = processStart;
  }

  /** The marker of this worker, for this process. */
  static OutOfMemoryMarker here() {
    String p = System.getProperty( PROPERTY );
    Path path = !Const.isEmpty( p ) ? Path.of( p ) : Path.of( Const.getKettleDirectory(), FILE );
    return new OutOfMemoryMarker( path, Instant.ofEpochMilli( ManagementFactory.getRuntimeMXBean().getStartTime() ) );
  }

  Path path() {
    return path;
  }

  /**
   * {@code {"reason":"out_of_memory","at":…}} for the registration, or null. A marker from after this process started
   * is this process's own: it ran out of memory and went on, so it hasn't exited yet.
   */
  Map<String, Object> lastExit() {
    try {
      if ( !Files.isRegularFile( path ) ) {
        offered = null;
        return null;
      }
      Instant at = Files.getLastModifiedTime( path ).toInstant();
      if ( !at.isBefore( processStart ) ) {
        offered = null;
        return null;
      }
      offered = at;
      Map<String, Object> m = new LinkedHashMap<>();
      m.put( "reason", "out_of_memory" );
      m.put( "at", at.toString() );
      return m;
    } catch ( IOException | SecurityException e ) {
      return null;
    }
  }

  /**
   * Tray took a registration: the marker it carried goes, so it counts once. One written since stays. Returns why
   * it couldn't be removed, or null.
   */
  String reported() {
    Instant at = offered;
    if ( at == null ) {
      return null;
    }
    offered = null;
    try {
      if ( Files.isRegularFile( path ) && Files.getLastModifiedTime( path ).toInstant().equals( at ) ) {
        Files.delete( path );
      }
      return null;
    } catch ( IOException | SecurityException e ) {
      return "couldn't remove " + path + ": " + e;
    }
  }
}
