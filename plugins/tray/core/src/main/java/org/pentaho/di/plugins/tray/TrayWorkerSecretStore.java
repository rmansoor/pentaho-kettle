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
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.LogChannel;

/**
 * Keeps the secret Tray issued to this worker (CWDI-182), next to the worker id, so a restarted Carte can register
 * again as the same worker. The file holds "{@code <workerId> <secret>}" and is readable by its owner only; a
 * secret saved for another worker id is ignored. A secret set by the operator ({@code TRAY_WORKER_SECRET} or
 * {@code <worker_secret>}) is never written here.
 */
public class TrayWorkerSecretStore {

  public static final String FILE_NAME = "tray-worker-secret";

  private final Path file;

  public TrayWorkerSecretStore( Path file ) {
    this.file = file;
  }

  /** {@code $KETTLE_HOME/.kettle/tray-worker-secret}. */
  public static TrayWorkerSecretStore inKettleHome() {
    return new TrayWorkerSecretStore( Paths.get( Const.getKettleDirectory(), FILE_NAME ) );
  }

  public Path getFile() {
    return file;
  }

  /** The saved secret for this worker id, or null. */
  public synchronized String read( String workerId ) {
    try {
      if ( !Files.isRegularFile( file ) ) {
        return null;
      }
      closeToOthers( file );
      String line = new String( Files.readAllBytes( file ), StandardCharsets.UTF_8 ).trim();
      int space = line.indexOf( ' ' );
      if ( space <= 0 || !line.substring( 0, space ).equals( workerId ) ) {
        return null;
      }
      String secret = line.substring( space + 1 ).trim();
      return secret.isEmpty() ? null : secret;
    } catch ( IOException e ) {
      warn( "Couldn't read the Tray worker secret from " + file + ": " + e.getMessage() );
      return null;
    }
  }

  /** Saves the secret, owner-readable only. Returns false (and warns) when it can't be written. */
  public synchronized boolean save( String workerId, String secret ) {
    try {
      Path parent = file.getParent();
      if ( parent != null ) {
        Files.createDirectories( parent );
      }
      Path tmp = file.resolveSibling( FILE_NAME + ".tmp" );
      Files.deleteIfExists( tmp );
      try {
        Files.createFile( tmp, PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      } catch ( UnsupportedOperationException notPosix ) {
        Files.createFile( tmp );
      }
      Files.write( tmp, ( workerId + " " + secret + System.lineSeparator() ).getBytes( StandardCharsets.UTF_8 ),
        StandardOpenOption.TRUNCATE_EXISTING );
      Files.move( tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE );
      return true;
    } catch ( IOException e ) {
      warn( "Couldn't save the Tray worker secret to " + file + " (" + e.getMessage() + "). This Carte can't "
        + "register again as the same worker after a restart; an admin will have to reset its secret in Tray." );
      return false;
    }
  }

  /** A file saved by an older version, or copied in by hand, may be readable by others: only its owner keeps rights. */
  static void closeToOthers( Path file ) {
    try {
      java.util.Set<java.nio.file.attribute.PosixFilePermission> mine = java.util.EnumSet.of(
        java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE );
      if ( !mine.containsAll( Files.getPosixFilePermissions( file ) ) ) {
        Files.setPosixFilePermissions( file, mine );
      }
    } catch ( UnsupportedOperationException notPosix ) {
      // Windows: the folder's own rights apply
    } catch ( IOException e ) {
      warn( "Couldn't make " + file + " readable by its owner only: " + e.getClass().getSimpleName() );
    }
  }

  private static void warn( String message ) {
    try {
      LogChannel.GENERAL.logError( message );
    } catch ( RuntimeException e ) {
      System.err.println( message );
    }
  }
}
