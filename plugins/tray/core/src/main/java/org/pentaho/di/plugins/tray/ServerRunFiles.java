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
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Set;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * A folder of its own for each server run's temporary files, for this worker's user only; it goes when the run ends. They
 * are kept per worker, because several Cartes can share one Kettle home: each clears only its own leftovers.
 */
final class ServerRunFiles {

  static final String FOLDER = "tray-runs";

  private ServerRunFiles() {
  }

  static Path inKettleHome( String workerId ) {
    return Paths.get( Const.getKettleDirectory(), FOLDER, fileName( workerId ) );
  }

  /** A worker id as a file name: readable, without any character that means something in a path, and different for each. */
  static String fileName( String workerId ) {
    try {
      byte[] hash = MessageDigest.getInstance( "SHA-256" ).digest( workerId.getBytes( StandardCharsets.UTF_8 ) );
      String readable = workerId.replaceAll( "[^A-Za-z0-9_-]", "_" );
      return readable.substring( 0, Math.min( 60, readable.length() ) ) + "-" + HexFormat.of().formatHex( hash, 0, 6 );
    } catch ( GeneralSecurityException e ) {
      throw new IllegalStateException( e );
    }
  }

  /** At start-up: what runs left behind when this worker was killed. */
  static void clear( Path workerFolder, LogChannelInterface log ) {
    try {
      if ( Files.exists( workerFolder, LinkOption.NOFOLLOW_LINKS ) ) {
        delete( workerFolder );
        log.logBasic( "Deleted temporary files of server runs that ended with this worker's last stop" );
      }
    } catch ( IOException e ) {
      log.logError( "Couldn't delete old temporary files of server runs in " + workerFolder + ": "
        + e.getClass().getSimpleName() );
    }
  }

  /**
   * A new folder for one run, with a random part in its name, for this worker's user only. The worker's folder and the
   * {@value #FOLDER} folder above it are closed to other users too, also when they were made before with wider rights.
   */
  static Path create( Path parent, String runId, int attempt ) throws IOException {
    Path above = parent.toAbsolutePath().getParent();
    if ( above != null && above.getFileName() != null && FOLDER.equals( above.getFileName().toString() ) ) {
      ownerOnlyFolder( above );
    }
    ownerOnlyFolder( parent );
    String prefix = runId + "-" + attempt + "-";
    try {
      Path made = Files.createTempDirectory( parent, prefix, PosixFilePermissions.asFileAttribute( OWNER_ONLY ) )
        .toAbsolutePath();
      closeToOthers( made );
      return made;
    } catch ( UnsupportedOperationException notPosix ) {
      return Files.createTempDirectory( parent, prefix ).toAbsolutePath();
    }
  }

  private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString( "rwx------" );

  /** Makes the folder (and those above it) when missing; the folder itself is then for its owner only. */
  static void ownerOnlyFolder( Path folder ) throws IOException {
    if ( !Files.isDirectory( folder, LinkOption.NOFOLLOW_LINKS ) ) {
      if ( folder.getParent() != null ) {
        Files.createDirectories( folder.getParent() );
      }
      try {
        Files.createDirectory( folder, PosixFilePermissions.asFileAttribute( OWNER_ONLY ) );
      } catch ( java.nio.file.FileAlreadyExistsException made ) {
        // Made at the same moment by another run: its rights are set below
      } catch ( UnsupportedOperationException notPosix ) {
        Files.createDirectories( folder );
      }
    }
    closeToOthers( folder );
  }

  /** Takes away the rights of group and others; skipped where files have no POSIX rights (Windows). */
  private static void closeToOthers( Path folder ) throws IOException {
    try {
      Set<PosixFilePermission> now = Files.getPosixFilePermissions( folder, LinkOption.NOFOLLOW_LINKS );
      if ( !OWNER_ONLY.containsAll( now ) ) {
        Set<PosixFilePermission> mine = EnumSet.copyOf( now );
        mine.retainAll( OWNER_ONLY );
        Files.setPosixFilePermissions( folder, mine );
      }
    } catch ( UnsupportedOperationException notPosix ) {
      // Windows: the rights of the folder above apply
    }
  }

  /** Deletes the folder and all in it. Links are deleted, not followed. */
  static void delete( Path folder ) throws IOException {
    if ( !Files.exists( folder, LinkOption.NOFOLLOW_LINKS ) ) {
      return;
    }
    Files.walkFileTree( folder, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult visitFile( Path file, BasicFileAttributes a ) throws IOException {
        Files.deleteIfExists( file );
        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult postVisitDirectory( Path dir, IOException e ) throws IOException {
        Files.deleteIfExists( dir );
        return FileVisitResult.CONTINUE;
      }
    } );
  }
}
