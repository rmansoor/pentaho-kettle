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
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.repository.Repository;

/**
 * One server run on this worker, from its package to its end: its secrets are hidden in all logs, it has a temporary
 * folder of its own, and it is stopped when its time is over.
 */
final class ServerRun {

  /** Log lines of a run can come a moment after its end. */
  static final long MASK_AFTER_END_SECONDS = 60;
  private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor( r -> {
    Thread t = new Thread( r, "TrayServerRuns" );
    t.setDaemon( true );
    return t;
  } );

  final ServerRunPackage content;
  final Repository repository;
  private final String key;
  private final Path temp;
  private final LogChannelInterface log;
  private final AtomicBoolean ended = new AtomicBoolean();
  private volatile ScheduledFuture<?> limit;

  private ServerRun( ServerRunPackage content, String key, Path temp, LogChannelInterface log ) {
    this.content = content;
    this.key = key;
    this.temp = temp;
    this.log = log;
    this.repository = ServerRunRepository.of( content, temp );
  }

  static ServerRun prepare( ServerRunPackage content, Path tempParent, LogChannelInterface log )
    throws ServerRunPackage.Refused, KettleException {
    ServerRunPackage.Preview preview = content.preview();
    if ( preview != null ) {
      // CWDI-329: a preview is of one step of a transformation, for a few rows.
      if ( !"transformation".equals( content.kind() ) ) {
        throw new ServerRunPackage.Refused( "a preview is of a transformation's step" );
      }
      if ( preview.step() == null || preview.step().isBlank() || preview.step().length() > 255 ) {
        throw new ServerRunPackage.Refused( "the preview names no step" );
      }
      if ( preview.rows() < 1 || preview.rows() > PreviewRows.MAX_ROWS ) {
        throw new ServerRunPackage.Refused( "a preview asks for 1 to " + PreviewRows.MAX_ROWS + " rows" );
      }
    }
    if ( !RunMasks.isInstalled() ) {
      throw new ServerRunPackage.Refused( "passwords can't be hidden in this worker's log: something else on it has "
        + "replaced the log filter. Restart the worker, and remove the plugin that does it" );
    }
    Path temp;
    try {
      temp = ServerRunFiles.create( tempParent, content.runId(), content.attempt() );
    } catch ( IOException e ) {
      throw new KettleException( "Couldn't make a temporary folder for the run in " + tempParent );
    }
    String key = temp.getFileName().toString();
    java.util.List<String> secrets = new java.util.ArrayList<>( content.mask() == null ? java.util.List.of() : content.mask() );
    secrets.add( content.token() );
    RunMasks.add( key, secrets );
    return new ServerRun( content, key, temp, log );
  }

  /** The run has started: {@code stop} is called if it is still running when its time is over. */
  void started( Runnable stop ) {
    Long seconds = content.limits() == null ? null : content.limits().get( "runSeconds" );
    if ( seconds != null && seconds > 0 ) {
      limit = TIMER.schedule( () -> {
        if ( !ended.get() ) {
          // In a thread of its own: a stop can hang, and the other runs' limits and masks wait for this timer.
          Thread t = new Thread( () -> {
            log.logError( "The run took longer than the " + seconds + " s the Pentaho Server allows; it is stopped" );
            stop.run();
          }, "TrayServerRunStop" );
          t.setDaemon( true );
          t.start();
        }
      }, seconds, TimeUnit.SECONDS );
      if ( ended.get() ) {
        limit.cancel( false );
      }
    }
  }

  /** The run has ended or didn't start. */
  void ended() {
    if ( !ended.compareAndSet( false, true ) ) {
      return;
    }
    if ( limit != null ) {
      limit.cancel( false );
    }
    if ( !RunMasks.isInstalled() ) {
      log.logError( "Something on this worker replaced the log filter during the run " + content.runId() + ": its passwords "
        + "may be in Kettle's log in plain text. Delete that log, change the passwords, and remove the plugin that does it" );
    }
    try {
      ServerRunFiles.delete( temp );
    } catch ( IOException e ) {
      log.logError( "Couldn't delete the run's temporary folder " + temp + ": " + e.getClass().getSimpleName() );
    }
    TIMER.schedule( () -> RunMasks.remove( key ), MASK_AFTER_END_SECONDS, TimeUnit.SECONDS );
  }
}
