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

import java.nio.file.Path;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/**
 * Keeps this Carte registered with Tray: registers once the web server is listening, sends a heartbeat every
 * {@code heartbeatSeconds} (Tray may change the interval in each reply), registers again when Tray answers 404, and
 * deregisters on shutdown.
 * <p>
 * Everything runs on one daemon thread, {@code TrayHeartbeat}, off the Jetty threads, so a slow Tray can't stall job
 * execution. Failures back off from 2 s to 5 min with jitter. A Tray outage never stops Carte, unless
 * {@code fail_on_error} is Y and the very first registration fails.
 */
public class TrayRegistrationService {

  public static final String LOG_CHANNEL = "TrayRegistration";

  enum State { NEW, REGISTERING, REGISTERED, STOPPED }

  private final TrayConfig config;
  private final WorkerSnapshot snapshot;
  private final TrayClient client;
  private final ScheduledExecutorService executor;
  private final Backoff backoff;
  private final LogChannelInterface log;
  /** SECONDS in production; tests use MILLISECONDS so a "heartbeat second" is quick. */
  private final TimeUnit heartbeatUnit;

  private final AtomicBoolean stopped = new AtomicBoolean();
  /** CWDI-366: keeps this worker's plugins in step with its wanted set; null when this PDI has no pdi-plugins. */
  private volatile PluginSyncAgent pluginSync;
  /**
   * How this worker exits to apply staged plugins (CWDI-366). {@code System.exit} ends the JVM that Carte runs in (the
   * worker package's launcher runs Carte in the same JVM), so the code becomes the java process's exit code.
   */
  private volatile java.util.function.IntConsumer exiter = System::exit;
  /** Set when this Carte is stopping but still finishing runs (CWDI-181). */
  private volatile boolean leaving;
  private volatile State state = State.NEW;
  /** True once Tray holds a record for this worker, so shutdown should delete it. */
  private volatile boolean registeredOnce;
  private volatile int heartbeatSeconds;
  private volatile String desiredState;
  private String lastFailure;
  private final TrayWorkerSecretStore secretStore;
  /** This worker's secret: set by the operator, saved from an earlier run, or issued by Tray; null until then. */
  private volatile String secret;

  /** How soon after a run ends Tray hears of it (CWDI-341); runs ending meanwhile go in the same heartbeat. */
  static final long END_BEAT_DELAY_MS = 50;
  /** How long a heartbeat waits for Kettle to call an ended run ended; then the regular heartbeat reports it. */
  static final long END_BEAT_WAIT_MS = 5_000;
  /** The next regular heartbeat; replaced by an earlier one when a run ends. Only changed on the heartbeat thread. */
  private volatile ScheduledFuture<?> nextBeat;
  /** Runs that ended and that Tray hasn't heard of yet, each with its deadline. */
  private final ConcurrentLinkedQueue<Ending> ending = new ConcurrentLinkedQueue<>();
  private final AtomicBoolean endBeatPlanned = new AtomicBoolean();

  private record Ending( BooleanSupplier settled, long until ) {
  }

  TrayRegistrationService( TrayConfig config, WorkerSnapshot snapshot, TrayClient client,
                           ScheduledExecutorService executor, Backoff backoff, LogChannelInterface log,
                           TimeUnit heartbeatUnit, TrayWorkerSecretStore secretStore ) {
    this.config = config;
    this.secretStore = secretStore;
    this.secret = config.getWorkerSecret() != null ? config.getWorkerSecret()
      : secretStore == null ? null : secretStore.read( config.getWorkerId() );
    this.snapshot = snapshot;
    this.client = client;
    this.executor = executor;
    this.backoff = backoff;
    this.log = log;
    this.heartbeatUnit = heartbeatUnit;
    this.heartbeatSeconds = config.getHeartbeatSeconds();
  }

  /** The service for a running Carte. */
  public static TrayRegistrationService create( TrayConfig config, SlaveServer slaveServer,
                                                TransformationMap transformations, JobMap jobs ) {
    ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor( r -> {
      Thread t = new Thread( r, "TrayHeartbeat" );
      t.setDaemon( true );
      return t;
    } );
    String version = PdiVersion.get();
    LogChannelInterface log = new LogChannel( LOG_CHANNEL );
    WorkerSnapshot snapshot = new WorkerSnapshot( config, slaveServer, new CarteRunSource( transformations, jobs ) );
    ServerRunFiles.clear( ServerRunFiles.inKettleHome( config.getWorkerId() ), log );
    offerRunKeys( config, snapshot, WorkerRunKeys.fileInKettleHome( config.getWorkerId() ), log );
    TrayRegistrationService service = new TrayRegistrationService( config, snapshot,
      new TrayClient( config, version ), executor, new Backoff(), log, TimeUnit.SECONDS,
      TrayWorkerSecretStore.inKettleHome() );
    warnAboutSharing( config, snapshot.runKeys() != null, System.getenv(), kettleProperties(), log );
    PdiPluginsCli cli = PdiPluginsCli.ofThisPdi();
    if ( cli.available() ) {
      service.pluginSync = new PluginSyncAgent( service.host(), cli::run,
        java.nio.file.Paths.get( System.getProperty( "java.io.tmpdir" ) ), Executors.newSingleThreadExecutor( r -> {
          Thread t = new Thread( r, "TrayPluginSync" );
          t.setDaemon( true );
          return t;
        } ), log );
    }
    return service;
  }

  /** Whether this worker keeps its plugins in step with Tray (CWDI-366): it has the pdi-plugins command line. */
  static boolean canSyncPlugins() {
    return PdiPluginsCli.ofThisPdi().available();
  }

  /** For tests: replaces {@code System.exit}. */
  void exiter( java.util.function.IntConsumer exiter ) {
    this.exiter = Objects.requireNonNull( exiter );
  }

  /** For tests. */
  void pluginSync( PluginSyncAgent agent ) {
    this.pluginSync = agent;
  }

  /** Sends a heartbeat now, on the heartbeat thread (CWDI-366: the last word before a restart); true when answered. */
  boolean beatNow() {
    try {
      return executor.submit( () -> {
        heartbeat();
        return lastFailure == null;
      } ).get( 15, TimeUnit.SECONDS );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
      return false;
    } catch ( java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
              | java.util.concurrent.RejectedExecutionException e ) {
      return false;
    }
  }

  /** What the plugin sync agent needs from this worker. */
  PluginSyncAgent.Host host() {
    TrayRegistrationService self = this;
    return new PluginSyncAgent.Host() {
      @Override
      public java.util.Map<String, String> installed() {
        java.util.Map<String, String> out = new java.util.TreeMap<>();
        for ( java.util.Map<String, Object> p : InstalledPlugins.report( w -> log.logDetailed( w ) ) ) {
          if ( InstalledPlugins.SOURCE_PLUGIN_MANAGER.equals( p.get( "source" ) ) && p.get( "version" ) != null ) {
            out.put( String.valueOf( p.get( "id" ) ), String.valueOf( p.get( "version" ) ) );
          }
        }
        return out;
      }

      @Override
      public void download( String sha256, java.nio.file.Path target, long maxBytes ) throws Exception {
        client.downloadPluginPackage( config.getWorkerId(), sha256, target, maxBytes, secret );
      }

      @Override
      public int activeRuns() {
        return self.activeRuns().size() + RunGate.starting();
      }

      @Override
      public void holdRuns() {
        RunGate.pause();
      }

      @Override
      public void releaseRuns() {
        RunGate.resume();
      }

      @Override
      public boolean drain() {
        try {
          return self.drain().get( 15, TimeUnit.SECONDS ) == Drained.YES;
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          return false;
        } catch ( Exception e ) {
          return false;
        }
      }

      @Override
      public boolean reportRuns() {
        try {
          return Boolean.TRUE.equals( self.reportRuns().get( GracefulStop.REPORT_MS, TimeUnit.MILLISECONDS ) );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
          return false;
        } catch ( Exception e ) {
          return false;
        }
      }

      @Override
      public boolean beatNow() {
        return self.beatNow();
      }

      @Override
      public void stopQuietly() {
        self.stopQuietly();
      }

      @Override
      public void exit( int code ) {
        exiter.accept( code );
      }

      @Override
      public void sleep( long ms ) throws InterruptedException {
        Thread.sleep( ms );
      }
    };
  }

  /**
   * A worker for runs of the Pentaho Server sends Tray its public keys and logs their fingerprint, for an administrator
   * to compare. Without keys it still registers: it shows up in Tray, and gets no runs.
   */
  static void offerRunKeys( TrayConfig config, WorkerSnapshot snapshot, Path file, LogChannelInterface log ) {
    if ( !config.isServerRunsOnly() ) {
      return;
    }
    try {
      RunMasks.install();
      OutputMasks.install();
      WorkerRunKeys keys = WorkerRunKeys.loadOrCreate( file );
      snapshot.setRunKeys( keys );
      log.logBasic( "This worker takes runs of the Pentaho Server only, from " + config.getPentahoServers()
        + ". Fingerprint of its keys, to compare in Tray before approving it: " + keys.fingerprint() );
    } catch ( LinkageError e ) {
      log.logError( "This worker can't take runs of the Pentaho Server: its Kettle can't hide passwords in logs. Use the "
        + "Kettle that belongs to the server" );
    } catch ( IOException e ) {
      log.logError( "This worker can't take runs of the Pentaho Server: its keys in " + file + " can't be used: "
        + e.getMessage() + ". Without that file it makes new keys, and an administrator must approve them in Tray" );
    }
  }

  /** Logs the advice of {@link WorkerSharing} (CWBA-1192), one line each. */
  static void warnAboutSharing( TrayConfig config, boolean holdsRunKeys, java.util.Map<String, String> env,
                                java.util.Properties kettleProperties, LogChannelInterface log ) {
    for ( String w : WorkerSharing.warnings( config, holdsRunKeys, env, kettleProperties ) ) {
      log.logMinimal( "WARN " + w );
    }
  }

  /** This worker's kettle.properties, or null when there is none or it can't be read. */
  private static java.util.Properties kettleProperties() {
    java.nio.file.Path f = java.nio.file.Paths.get( org.pentaho.di.core.Const.getKettlePropertiesFilename() );
    if ( !java.nio.file.Files.isRegularFile( f ) ) {
      return null;
    }
    java.util.Properties p = new java.util.Properties();
    try ( java.io.Reader r = java.nio.file.Files.newBufferedReader( f, java.nio.charset.StandardCharsets.UTF_8 ) ) {
      p.load( r );
      return p;
    } catch ( java.io.IOException | RuntimeException e ) {
      return null;
    }
  }

  /** This worker's keys for runs of the Pentaho Server, or null. */
  WorkerRunKeys runKeys() {
    return snapshot.runKeys();
  }

  /** Whether this worker refuses every job that isn't a run of the Pentaho Server. */
  boolean isServerRunsOnly() {
    return config.isServerRunsOnly();
  }

  /**
   * Starts registration. With {@code fail_on_error=N} it returns at once and registers in the background. With Y it
   * registers before returning, and throws if that fails, so Carte can exit.
   */
  public void start() throws KettleException {
    log.logBasic( "Registering with Tray at " + config.getUrl() + " as " + config.getWorkerId() + " ("
      + config.getAdvertisedUrl() + ")" );
    if ( config.isLogAllowHttp() ) {
      log.logBasic( "WARNING: log_allow_http is Y, so this worker sends run logs to Tray over plain http when asked. "
        + "Anyone on that network path can read them" );
    }
    state = State.REGISTERING;
    if ( config.isFailOnError() ) {
      try {
        onRegistered( client.register( snapshot.registration(), secret ) );
      } catch ( TrayClient.TrayException e ) {
        stop();
        throw new KettleException( "Carte did not start: registering with Tray failed and fail_on_error is Y: "
          + ( e.isSecretRefused() ? secretRefusedMessage() : e.getMessage() ) );
      }
      nextBeat = schedule( this::heartbeat, heartbeatSeconds, heartbeatUnit );
    } else {
      schedule( this::register, 0, TimeUnit.MILLISECONDS );
    }
  }

  /** Stops the heartbeat and deregisters (3 s timeout). Safe to call more than once and from any thread. */
  /** This worker's current secret, for checking Tray's signature on its calls (CWDI-217); null until it has one. */
  String secret() {
    return secret;
  }

  /** This worker's Tray configuration. */
  TrayConfig config() {
    return config;
  }

  public void stop() {
    stop( true );
  }

  /**
   * Stops the heartbeat without deregistering (CWDI-459): the worker registers again at once, as a new process, and
   * Tray ends the runs of the old one then.
   */
  void stopQuietly() {
    stop( false );
  }

  private void stop( boolean deregister ) {
    if ( !stopped.compareAndSet( false, true ) ) {
      return;
    }
    state = State.STOPPED;
    executor.shutdownNow();
    try {
      // Let an in-flight registration finish, so it can't land after the DELETE.
      executor.awaitTermination( TrayClient.DEREGISTER_TIMEOUT_MS, TimeUnit.MILLISECONDS );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
    if ( registeredOnce && deregister ) {
      try {
        client.deregister( config.getWorkerId(), secret );
        log.logBasic( "Deregistered from Tray" );
      } catch ( TrayClient.TrayException e ) {
        log.logBasic( "Couldn't deregister from Tray (" + e.getMessage()
          + "); Tray will mark this worker offline when its lease ends" );
      }
    }
    client.close();
  }

  State getState() {
    return state;
  }

  int getHeartbeatSeconds() {
    return heartbeatSeconds;
  }

  String getDesiredState() {
    return desiredState;
  }

  // ---- Leaving (CWDI-181), used by GracefulStop. The calls run on the heartbeat thread, where the secret and the
  // snapshot belong, so a caller waits for them with a limit of its own.

  /** What Tray said to this worker draining itself. */
  enum Drained { YES, OLD_TRAY, NOT_YET }

  /** The runs going on this Carte, whoever started them. */
  List<WorkerSnapshot.Run> activeRuns() {
    return snapshot.activeRuns();
  }

  /** Asks Tray for no new jobs. NOT_YET when Tray can't be asked now: ask again later. */
  Future<Drained> drain() {
    leaving = true;
    return executor.submit( this::drainNow );
  }

  private Drained drainNow() {
    if ( !registeredOnce ) {
      return Drained.NOT_YET; // onRegistered drains, should the registration still succeed
    }
    try {
      client.drain( config.getWorkerId(), secret );
      return Drained.YES;
    } catch ( TrayClient.TrayException e ) {
      if ( e.isNotAllowed() ) {
        return Drained.OLD_TRAY;
      }
      log.logDetailed( "Couldn't drain this worker in Tray yet: " + e.getMessage() );
      if ( e.isUnknownWorker() ) {
        // Tray gave this worker up, e.g. after an outage, and may count its jobs as lost. Come back, then drain again.
        try {
          snapshot.forgetReported();
          onRegistered( client.register( snapshot.registration(), secret ), false );
        } catch ( TrayClient.TrayException again ) {
          log.logDetailed( "Couldn't register with Tray again yet: " + again.getMessage() );
        }
      }
      return Drained.NOT_YET;
    }
  }

  /** Sends what Tray doesn't know yet, normally how the last runs ended; true when Tray has all of it. */
  Future<Boolean> reportRuns() {
    return executor.submit( () -> {
      if ( !registeredOnce ) {
        return true; // Tray never had this worker, so it's waiting for nothing
      }
      while ( !snapshot.allReported() ) {
        WorkerSnapshot.Beat beat = snapshot.nextHeartbeat();
        TrayClient.Ack ack;
        try {
          ack = client.heartbeat( config.getWorkerId(), beat.getBody(), secret );
        } catch ( TrayClient.TrayException e ) {
          log.logDetailed( "Couldn't report the last runs to Tray yet: " + e.getMessage() );
          if ( e.isUnknownWorker() ) {
            snapshot.forgetReported();
            onRegistered( client.register( snapshot.registration(), secret ) );
          }
          return false;
        }
        if ( ack.acceptedSeq < beat.getSeq() ) {
          return false;
        }
        snapshot.acknowledge( beat );
      }
      return true;
    } );
  }

  private void register() {
    if ( stopped.get() ) {
      return;
    }
    try {
      onRegistered( client.register( snapshot.registration(), secret ) );
      nextBeat = schedule( this::heartbeat, heartbeatSeconds, heartbeatUnit );
    } catch ( TrayClient.TrayException e ) {
      if ( e.isSecretRefused() ) {
        // Keep retrying (slowly): an admin may reset the secret, after which this registration succeeds.
        failedWith( secretRefusedMessage() );
      } else {
        failed( "register with", e );
      }
      schedule( this::register, backoff.next(), TimeUnit.MILLISECONDS );
    } catch ( RuntimeException e ) {
      failed( "register with", new TrayClient.TrayException( 0, e.toString(), e ) );
      schedule( this::register, backoff.next(), TimeUnit.MILLISECONDS );
    }
  }

  private void onRegistered( TrayClient.Lease lease ) {
    onRegistered( lease, leaving ); // registering ends a drain
  }

  private void onRegistered( TrayClient.Lease lease, boolean drainAgain ) {
    state = State.REGISTERED;
    registeredOnce = true;
    backoff.reset();
    lastFailure = null;
    if ( lease.heartbeatSeconds > 0 ) {
      heartbeatSeconds = lease.heartbeatSeconds;
    }
    if ( lease.workerSecret != null ) {
      secret = lease.workerSecret;
      if ( config.getWorkerSecret() == null && secretStore != null && secretStore.save( config.getWorkerId(), secret ) ) {
        log.logBasic( "Tray issued this worker its secret; saved in " + secretStore.getFile() );
      }
    }
    log.logBasic( "Registered with Tray: state " + lease.workerState + ", heartbeat every " + heartbeatSeconds + " s" );
    String kept = snapshot.lastExitReported();
    if ( kept != null ) {
      log.logError( "Tray knows this worker ran out of memory, but the marker stays and would be reported again: "
        + kept );
    }
    if ( drainAgain ) {
      drainNow();
    }
  }

  /**
   * A run on this Carte has ended (CWDI-341): Tray hears of it now, not with the next heartbeat, so its slot can take
   * the next job. {@code settled} says when Kettle calls the run ended. Runs that end close together share one
   * heartbeat. While Tray can't be reached, the regular heartbeat with its pauses stays in charge.
   */
  void runEnded( BooleanSupplier settled ) {
    if ( stopped.get() ) {
      return;
    }
    ending.add( new Ending( settled, System.currentTimeMillis() + END_BEAT_WAIT_MS ) );
    planEndBeat();
  }

  private void planEndBeat() {
    if ( endBeatPlanned.compareAndSet( false, true ) ) {
      if ( schedule( this::endBeat, END_BEAT_DELAY_MS, TimeUnit.MILLISECONDS ) == null ) {
        endBeatPlanned.set( false );
      }
    }
  }

  private void endBeat() {
    endBeatPlanned.set( false );
    if ( stopped.get() || state != State.REGISTERED || lastFailure != null ) {
      ending.clear(); // the regular heartbeat reports these runs
      return;
    }
    long now = System.currentTimeMillis();
    boolean due = false;
    for ( Ending e : ending ) {
      boolean settled = e.settled().getAsBoolean();
      if ( settled || e.until() < now ) {
        ending.remove( e );
        due |= settled;
      }
    }
    if ( due ) {
      ScheduledFuture<?> regular = nextBeat;
      if ( regular != null ) {
        regular.cancel( false );
      }
      heartbeat(); // plans the next regular one
    }
    if ( !ending.isEmpty() ) {
      planEndBeat();
    }
  }

  private void heartbeat() {
    if ( stopped.get() ) {
      return;
    }
    WorkerSnapshot.Beat beat = snapshot.nextHeartbeat();
    PluginSyncAgent sync = pluginSync;
    java.util.Map<String, Object> syncReport = sync == null ? null : sync.report();
    if ( syncReport != null ) {
      beat.getBody().put( "pluginSync", syncReport ); // CWDI-366
    }
    try {
      TrayClient.Ack ack = client.heartbeat( config.getWorkerId(), beat.getBody(), secret );
      if ( ack.acceptedSeq >= beat.getSeq() ) {
        snapshot.acknowledge( beat );
      }
      if ( sync != null ) {
        sync.onAck( ack.plugins );
      }
      if ( lastFailure != null ) {
        log.logBasic( "Tray is reachable again" );
        lastFailure = null;
      }
      backoff.reset();
      if ( ack.heartbeatSeconds > 0 && ack.heartbeatSeconds != heartbeatSeconds ) {
        log.logBasic( "Tray changed the heartbeat interval to " + ack.heartbeatSeconds + " s" );
        heartbeatSeconds = ack.heartbeatSeconds;
      }
      if ( !Objects.equals( ack.desiredState, desiredState ) ) {
        if ( "DRAINING".equals( ack.desiredState ) ) {
          log.logBasic( "Tray is draining this worker: it keeps its current work and gets no new runs from Tray" );
        } else if ( "DRAINING".equals( desiredState ) ) {
          log.logBasic( "Tray resumed dispatching to this worker" );
        }
        desiredState = ack.desiredState;
      }
      if ( log.isDetailed() ) {
        log.logDetailed( "Heartbeat " + beat.getSeq() + " sent: " + beat.getReported().size() + " run update(s), state "
          + ack.workerState );
      }
      nextBeat = schedule( this::heartbeat, heartbeatSeconds, heartbeatUnit );
    } catch ( TrayClient.TrayException e ) {
      if ( e.isUnknownWorker() || e.isSecretRefused() ) {
        log.logBasic( e.isUnknownWorker() ? "Tray no longer knows this worker; registering again"
          : "Tray refused this worker's secret; registering again" );
        snapshot.forgetReported();
        state = State.REGISTERING;
        schedule( this::register, 0, TimeUnit.MILLISECONDS );
      } else {
        failed( "send a heartbeat to", e );
        nextBeat = schedule( this::heartbeat, heartbeatRetryMs(), TimeUnit.MILLISECONDS );
      }
    } catch ( RuntimeException e ) {
      failed( "send a heartbeat to", new TrayClient.TrayException( 0, e.toString(), e ) );
      nextBeat = schedule( this::heartbeat, heartbeatRetryMs(), TimeUnit.MILLISECONDS );
    }
  }

  /**
   * How long to wait before retrying a failed heartbeat: the back-off, but never longer than the heartbeat interval
   * (CWDI-433). A registered worker keeps beating at its interval while Tray is unreachable, so it reports its runs,
   * including ones that ended meanwhile, within one interval of Tray coming back, and well inside its lease. The
   * back-off's jitter still spreads the first retries of a fleet that lost Tray at the same moment.
   */
  long heartbeatRetryMs() {
    return Math.min( backoff.next(), Math.max( 1L, heartbeatUnit.toMillis( heartbeatSeconds ) ) );
  }

  /** What to do when Tray says this worker id belongs to a worker with another secret. */
  private String secretRefusedMessage() {
    return "Tray already has a worker " + config.getWorkerId() + " with a different secret. If this is the same "
      + "machine and its saved secret (" + ( secretStore == null ? "none" : secretStore.getFile() ) + ") was lost, "
      + "ask a Tray admin to reset the worker's secret (POST /api/v1/workers/" + config.getWorkerId()
      + "/reset-secret), or set " + TrayConfig.ENV_WORKER_SECRET + ". If it's another machine, give it its own "
      + TrayConfig.ENV_WORKER_ID + ".";
  }

  /** The first failure of a kind is an error; repeats of the same failure are logged at Basic. */
  private void failed( String action, TrayClient.TrayException e ) {
    failedWith( "Couldn't " + action + " Tray: " + e.getMessage() );
  }

  private void failedWith( String message ) {
    if ( message.equals( lastFailure ) ) {
      log.logBasic( message + " (retrying)" );
    } else {
      log.logError( message + "; Carte keeps running and will retry" );
      lastFailure = message;
    }
  }

  private ScheduledFuture<?> schedule( Runnable task, long delay, TimeUnit unit ) {
    if ( stopped.get() ) {
      return null;
    }
    try {
      return executor.schedule( task, delay, unit );
    } catch ( RejectedExecutionException e ) {
      return null; // stopping
    }
  }
}
