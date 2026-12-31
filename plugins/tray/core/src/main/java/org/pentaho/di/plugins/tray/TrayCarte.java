/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.time.Instant;

import java.util.Map;
import java.util.function.IntConsumer;

import org.apache.commons.vfs2.FileObject;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.util.Utils;
import org.pentaho.di.core.vfs.KettleVFS;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.www.CarteSingleton;
import org.pentaho.di.www.SlaveServerConfig;
import org.pentaho.di.www.WebServer;
import org.w3c.dom.Document;
import org.w3c.dom.Node;

/**
 * Starts and stops this Carte's Tray registration from the CarteStartup and CarteShutdown extension points. Holds the
 * one running {@link TrayRegistrationService}.
 */
public final class TrayCarte {

  /** How the plugin turns Carte's state into a registration; replaced in tests. */
  interface Factory {
    TrayRegistrationService create( TrayConfig config, SlaveServer slaveServer );
  }

  private static final Object LOCK = new Object();
  private static TrayRegistrationService running;
  /** How the running registration was made, to make it again after a restart (CWDI-459). */
  private static Factory madeBy;
  private static TrayConfig madeWith;
  private static SlaveServer madeFor;
  /** Set once this Carte has begun to stop, by SIGTERM or the stop file (CWDI-391): only one stop ever runs. */
  private static final java.util.concurrent.atomic.AtomicBoolean STOPPING = new java.util.concurrent.atomic.AtomicBoolean();

  private TrayCarte() {
  }

  /** Called once Jetty is listening. Never throws: a Tray problem must not stop Carte unless fail_on_error is Y. */
  static void start( LogChannelInterface log, WebServer webServer ) {
    SlaveServerConfig config = CarteSingleton.getSlaveServerConfig();
    start( log, webServer, config, System.getenv(), ( trayConfig, slaveServer ) -> TrayRegistrationService.create(
        trayConfig, slaveServer, CarteSingleton.getInstance().getTransformationMap(),
        CarteSingleton.getInstance().getJobMap() ), TrayWorkerIdStore.inKettleHome(), System::exit );
    if ( running() != null ) {
      // CWDI-642: a worker configured only by Carte's file gets its logging limits now
      TrayLoggingDefaults.ensure( log, config, System.getenv() );
      // CWDI-444: one run can't take its neighbours down by filling the heap
      MemoryGuard.start( log, System.getenv( MemoryGuard.PERCENT_SETTING ),
        System.getenv( MemoryGuard.DEFAULT_LIMIT_SETTING ), System.getenv( MemoryGuard.PERIOD_SETTING ),
        System.getenv( MemoryGuard.RAMP_SETTING ), running().config().getSlots(), CarteSingleton.getInstance().getTransformationMap(),
        CarteSingleton.getInstance().getJobMap() );
      // CWDI-645: an ended run's log moves to a file, and the run lets go of its memory
      EndedRuns.start( log, running().config().getWorkerId(), EndedRuns::setting,
        CarteSingleton.getInstance().getTransformationMap(), CarteSingleton.getInstance().getJobMap() );
    }
  }

  static void start( LogChannelInterface log, WebServer webServer, SlaveServerConfig config, Map<String, String> env,
                     Factory factory, TrayWorkerIdStore workerIds, IntConsumer exit ) {
    SlaveServer slaveServer = config == null ? null : config.getSlaveServer();
    TrayConfig trayConfig;
    try {
      trayConfig = TrayConfig.resolve( env, readTrayBlock( config ), slaveServer, workerIds );
    } catch ( KettleException e ) {
      log.logError( e.getMessage() + ". Carte is running but is not registered with Tray." );
      return;
    }
    if ( !trayConfig.isEnabled() ) {
      return;
    }

    TrayRegistrationService service = factory.create( trayConfig, slaveServer );
    synchronized ( LOCK ) {
      if ( running != null ) {
        running.stop();
      }
      running = service;
      madeBy = factory;
      madeWith = trayConfig;
      madeFor = slaveServer;
    }
    if ( trayConfig.getShutdownWaitSeconds() > 0 ) {
      finishRunsBeforeStopping( log, trayConfig.getShutdownWaitSeconds() );
    }
    String stopFile = env.get( StopFile.SETTING );
    if ( stopFile != null && !stopFile.isBlank() ) {
      int seconds = trayConfig.getShutdownWaitSeconds();
      StopFile.watch( log, java.nio.file.Paths.get( stopFile.trim() ), STOPPING, seconds > 0 ? () -> finishRuns( log, seconds )
        : () -> { }, exit );
    }
    try {
      service.start();
    } catch ( KettleException e ) {
      // fail_on_error=Y and the first registration failed: stop Carte with a non-zero exit, as configured.
      log.logError( e.getMessage() );
      if ( webServer != null ) {
        webServer.stopServer();
      }
      exit.accept( 1 );
    }
  }

  /** Only reached in a standalone Carte: nothing else calls the CarteStartup extension point. */
  private static void finishRunsBeforeStopping( LogChannelInterface log, int seconds ) {
    boolean installed = SigtermHandler.install( log, STOPPING, () -> finishRuns( log, seconds ) );
    if ( installed ) {
      log.logBasic( "When told to stop (SIGTERM), this Carte first finishes its running work, for up to " + seconds
        + " s" );
    } else {
      log.logError( "shutdown_wait_seconds is set, but this Java doesn't let Carte handle SIGTERM (is it started with "
        + "-Xrs?). Carte stops at once when told to, and Tray counts its running jobs as lost" );
    }
  }

  private static void finishRuns( LogChannelInterface log, int seconds ) {
    TrayRegistrationService service = running();
    if ( service != null ) {
      new GracefulStop( service, log, seconds * 1000L, GracefulStop.REPORT_MS ).run();
    }
  }

  /** Called when Carte stops, on every shutdown path. */
  static void stop() {
    MemoryGuard.stop();
    EndedRuns.stop();
    TrayRegistrationService service;
    synchronized ( LOCK ) {
      service = running;
      running = null;
    }
    if ( service != null ) {
      service.stop();
    }
  }

  /** Stops the heartbeat for a restart, without deregistering (CWDI-459). */
  static void pauseRegistration() {
    TrayRegistrationService service = running();
    if ( service != null ) {
      service.stopQuietly();
    }
  }

  /**
   * Registers again as a process started at {@code at} (CWDI-459), with the same id, secret and keys, so an approval
   * holds. Registration goes on in the background, as with fail_on_error=N, so a Tray that isn't answering can't stop
   * the restart.
   */
  static void registerAgain( LogChannelInterface log, Instant at, Map<String, Object> note ) {
    WorkerSnapshot.restarted( at, note );
    TrayRegistrationService service;
    synchronized ( LOCK ) {
      if ( madeBy == null ) {
        return;
      }
      if ( running != null ) {
        running.stopQuietly();
      }
      service = madeBy.create( madeWith.inBackground(), madeFor );
      running = service;
    }
    try {
      service.start();
    } catch ( KettleException e ) {
      log.logError( "Couldn't register with Tray again after the restart: " + e.getMessage() );
    }
  }

  /** The running registration, or null. */
  static TrayRegistrationService running() {
    synchronized ( LOCK ) {
      return running;
    }
  }

  /** The address the running worker gives Tray, or null when the worker isn't registering (CWDI-530). */
  static String advertisedUrl() {
    TrayRegistrationService service = running();
    return service == null ? null : service.config().getAdvertisedUrl();
  }

  /**
   * The {@code <tray>} block of the config file Carte was started with. Carte started as {@code carte.sh host port}
   * has no file, and is configured by environment variables only.
   */
  static TraySettings readTrayBlock( SlaveServerConfig config ) throws KettleException {
    if ( config == null || Utils.isEmpty( config.getFilename() ) ) {
      return new TraySettings();
    }
    try {
      FileObject file = KettleVFS.getFileObject( config.getFilename() );
      Document document = XMLHandler.loadXMLFile( file );
      Node configNode = XMLHandler.getSubNode( document, SlaveServerConfig.XML_TAG );
      return TraySettings.fromXml( XMLHandler.getSubNode( configNode, TraySettings.XML_TAG ) );
    } catch ( Exception e ) {
      throw new KettleException( "Couldn't read the <tray> block from " + config.getFilename() + ": " + e.getMessage(),
        e );
    }
  }
}
