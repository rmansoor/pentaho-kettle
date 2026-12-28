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

import java.util.Map;
import java.util.UUID;

import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.core.parameters.UnknownParamException;
import org.pentaho.di.core.util.Utils;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobAdapter;
import org.pentaho.di.job.JobConfiguration;
import org.pentaho.di.job.JobExecutionConfiguration;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.repository.ObjectId;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.repository.RepositoryDirectory;
import org.pentaho.di.repository.RepositoryDirectoryInterface;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransAdapter;
import org.pentaho.di.trans.TransConfiguration;
import org.pentaho.di.trans.TransExecutionConfiguration;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.SlaveServerConfig;
import org.pentaho.di.www.SocketRepository;
import org.pentaho.di.www.TransformationMap;

/**
 * Starts a job or transformation in the background, registered in Carte's maps like {@code executeJob} does, so it
 * shows on {@code /kettle/status/} and in the heartbeat's run updates (with {@code TRAY_JOB_ID} set). Unlike
 * {@code executeTrans}, it returns as soon as the run has started.
 *
 * <p>When the running {@link TrayRegistrationService} has a secret, a {@link RunEventPusher} is started for each
 * dispatched run and {@link RunEventAttacher} wires it to the Kettle listeners (CWDI-209).
 */
public class KettleRunStarter implements TrayRunServlet.RunStarter {

  /** Creates a pusher for a dispatched run; replaced in tests. */
  interface PusherFactory {
    /** Returns a started pusher, or {@code null} when event relay is not configured (no secret yet). */
    RunEventPusher create( String trayJobId, String carteId );
  }

  private final TransformationMap transformations;
  private final JobMap jobs;
  private final SocketRepository sockets;
  private final PusherFactory pusherFactory;
  private final PackageSource packages;

  public KettleRunStarter( TransformationMap transformations, JobMap jobs, SocketRepository sockets ) {
    this( transformations, jobs, sockets, livePusherFactory() );
  }

  KettleRunStarter( TransformationMap transformations, JobMap jobs, SocketRepository sockets,
                    PusherFactory pusherFactory ) {
    this( transformations, jobs, sockets, pusherFactory, livePackages() );
  }

  KettleRunStarter( TransformationMap transformations, JobMap jobs, SocketRepository sockets,
                    PusherFactory pusherFactory, PackageSource packages ) {
    this.packages = packages;
    this.transformations = transformations;
    this.jobs = jobs;
    this.sockets = sockets;
    this.pusherFactory = pusherFactory;
  }

  /**
   * Returns a factory that creates real pushers from the live registration, or null pushers when the secret or Tray
   * URL is not yet available.
   */
  static PusherFactory livePusherFactory() {
    return ( trayJobId, carteId ) -> {
      TrayRegistrationService reg = TrayCarte.running();
      if ( reg == null || reg.secret() == null ) {
        return null; // not registered with Tray: no one to send events to
      }
      TrayConfig config = reg.config();
      return RunEventPusher.start( config.getUrl(), config.getToken(), trayJobId, config.getWorkerId(), carteId,
        reg::secret, new LogChannel( "TrayEvents" ) );
    };
  }

  @Override
  public TrayRunServlet.Started start( TrayRunRequest r ) throws TrayRunServlet.NotFoundException, KettleException,
    ServerRunClaim.Unreachable, ServerRunPackage.Refused {
    if ( r.isServerRun() ) {
      return startServerRun( r );
    }
    Repository repository = r.repository ? repository( r ) : null;
    return start( r, new Work( repository, r.parameters, r.variables, r.logLevel, null ) );
  }

  /** What runs, apart from Tray's request: for a server run it all comes from the package. */
  private record Work( Repository repository, Map<String, String> parameters, Map<String, String> variables,
                       String logLevel, ServerRun server ) {
  }

  /** Where a server run's package comes from; replaced in tests. */
  interface PackageSource {
    ServerRunPackage fetch( TrayRunRequest r ) throws ServerRunClaim.Unreachable, ServerRunPackage.Refused;
  }

  static PackageSource livePackages() {
    return r -> {
      TrayRegistrationService running = TrayCarte.running();
      WorkerRunKeys keys = running == null ? null : running.runKeys();
      if ( keys == null ) {
        throw new ServerRunPackage.Refused( "this worker has no keys for runs of the Pentaho Server; see its log" );
      }
      return new ServerRunClaim().fetch( r, running.config().getWorkerId(), keys, running.config().getPentahoServers() );
    };
  }

  private TrayRunServlet.Started startServerRun( TrayRunRequest r ) throws TrayRunServlet.NotFoundException,
    KettleException, ServerRunClaim.Unreachable, ServerRunPackage.Refused {
    ServerRunPackage p = packages.fetch( r );
    ServerRun run = ServerRun.prepare( p, ServerRunFiles.inKettleHome( p.workerId() ), new LogChannel( "TrayServerRun" ) );
    boolean started = false;
    try {
      TrayRunServlet.Started answer = start( r, new Work( run.repository, p.parametersOrNone(), p.variablesOrNone(),
        p.logLevel(), run ) );
      started = true;
      return answer;
    } catch ( RunCannotStart e ) {
      throw e.masked(); // while the run's passwords are still known
    } finally {
      if ( !started ) {
        run.ended();
      }
    }
  }

  private TrayRunServlet.Started start( TrayRunRequest r, Work work ) throws TrayRunServlet.NotFoundException,
    KettleException {
    LogLevel logLevel = work.logLevel == null ? LogLevel.BASIC : LogLevel.getLogLevelForCode( work.logLevel );
    String carteId = UUID.randomUUID().toString();
    SimpleLoggingObject logObject = new SimpleLoggingObject( TrayRunServlet.CONTEXT_PATH, LoggingObjectType.CARTE, null );
    logObject.setContainerObjectId( carteId );
    logObject.setLogLevel( logLevel );
    return r.kind == TrayRunRequest.Kind.TRANS
      ? startTrans( r, work, logLevel, carteId, logObject )
      : startJob( r, work, logLevel, carteId, logObject );
  }

  private TrayRunServlet.Started startTrans( TrayRunRequest r, Work work, LogLevel logLevel, String carteId,
                                             SimpleLoggingObject logObject )
    throws TrayRunServlet.NotFoundException, KettleException {
    Repository repository = work.repository;
    TransMeta meta = work.server != null
      ? withValues( (TransMeta) serverMain( repository, work.variables ), work.parameters, work.variables )
      : loadTrans( r, repository, work.parameters, work.variables );
    RunCannotStart.checkPlugins( meta );
    meta.setVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE, r.trayJobId );
    if ( r.memoryLimitMb > 0 ) {
      meta.setVariable( MemoryGuard.LIMIT_VARIABLE, Integer.toString( r.memoryLimitMb ) ); // CWDI-444
    }
    // CWDI-329: a preview runs only its step and what feeds it, and keeps that step's rows for Tray.
    ServerRunPackage.Preview preview = work.server == null ? null : work.server.content.preview();
    PreviewRows.Kept kept = null;
    if ( preview != null ) {
      upstreamOnly( meta, preview.step() );
      kept = new PreviewRows.Kept( KettleRowOpener.fields( meta.getStepFields( preview.step() ) ), preview.rows() );
    }
    final PreviewRows.Kept rows = kept;

    TransExecutionConfiguration config = new TransExecutionConfiguration();
    config.setLogLevel( logLevel );
    Trans trans = new Trans( meta, logObject );
    trans.setRepository( repository );
    trans.setSocketRepository( sockets );
    // Holds its slot from the moment it is in Carte's list (CWDI-341), while the steps are prepared.
    RunEnds.starting( carteId );
    try {
      transformations.addTransformation( meta.getName(), carteId, trans, new TransConfiguration( meta, config ) );
      trans.setContainerObjectId( carteId );
      try {
        trans.prepareExecution( null );
      } catch ( KettleException e ) {
        throw trans.isStopped() ? RunCannotStart.stepsFailed( trans ) : e;
      }
      // Only now: a failed preparation is ended by startServerRun, once the answer has its passwords hidden.
      if ( work.server != null ) {
        trans.addTransListener( new TransAdapter() {
          @Override
          public void transFinished( Trans t ) {
            if ( rows != null ) {
              // CWDI-509: a failed step also marks the transformation stopped, so errors decide alone. A stop
              // without errors is the preview having its rows, or Tray stopping the run: the kept rows stand.
              PreviewRows.ended( r.trayJobId, rows, t.getErrors() > 0 ? KettleRowOpener.endError( t ) : null );
            }
            work.server.ended();
          }
        } );
      }
      if ( rows != null ) {
        keep( trans, preview.step(), rows );
        PreviewRows.collect( r.trayJobId, rows );
      }
      // Live events to Tray (CWDI-209): attached once the steps exist, before they start.
      RunEventPusher pusher = pusherFactory.create( r.trayJobId, carteId );
      RunEventAttacher.Detach events = pusher == null ? null : RunEventAttacher.attach( trans, pusher );
      try {
        trans.startThreads();
        if ( work.server != null ) {
          work.server.started( trans::stopAll );
        }
      } catch ( KettleException | RuntimeException e ) {
        if ( events != null ) {
          events.detach();
        }
        if ( rows != null ) {
          PreviewRows.ended( r.trayJobId, rows, "the transformation didn't start" );
        }
        throw e;
      }
    } finally {
      RunEnds.started( carteId, 0 );
    }
    return new TrayRunServlet.Started( carteId, meta.getName() );
  }

  /**
   * For a preview (CWDI-329): keeps only the step and the steps that feed it, directly or not, so nothing downstream
   * runs: no writes to tables or files after the previewed step. As the Pentaho Server does for its own previews.
   *
   * @throws RunCannotStart when the transformation has no such step: no worker would find it (CWDI-387)
   */
  static void upstreamOnly( TransMeta meta, String stepName ) throws RunCannotStart {
    org.pentaho.di.trans.step.StepMeta target = meta.findStep( stepName );
    if ( target == null ) {
      throw new RunCannotStart( RunCannotStart.CANNOT_LOAD, "the transformation has no step '" + stepName + "' to preview" );
    }
    java.util.Set<org.pentaho.di.trans.step.StepMeta> keep = new java.util.HashSet<>();
    java.util.Deque<org.pentaho.di.trans.step.StepMeta> todo = new java.util.ArrayDeque<>( java.util.List.of( target ) );
    while ( !todo.isEmpty() ) {
      org.pentaho.di.trans.step.StepMeta s = todo.pop();
      if ( keep.add( s ) ) {
        todo.addAll( meta.findPreviousSteps( s, true ) );
      }
    }
    for ( int i = meta.nrTransHops() - 1; i >= 0; i-- ) {
      org.pentaho.di.trans.TransHopMeta h = meta.getTransHop( i );
      if ( !keep.contains( h.getFromStep() ) || !keep.contains( h.getToStep() ) ) {
        meta.removeTransHop( i );
      }
    }
    for ( int i = meta.nrSteps() - 1; i >= 0; i-- ) {
      if ( !keep.contains( meta.getStep( i ) ) ) {
        meta.removeStep( i );
      }
    }
    // A source step previewed on its own is left in no hop, and Kettle runs such a step only when it is drawn
    // (TransMeta.getTransHopSteps). A file without <draw> would then preview nothing.
    if ( !meta.isStepUsedInTransHops( target ) ) {
      target.setDraw( true );
    }
  }

  /**
   * The step's rows go to {@code kept}, masked, until it has as many as the preview keeps (CWDI-329). Then the run's
   * inputs are stopped, on a thread of its own, and it finishes: the rest isn't wanted, and a large source shouldn't
   * hold the slot.
   */
  private static void keep( Trans trans, String step, PreviewRows.Kept kept ) {
    java.util.concurrent.atomic.AtomicBoolean stopping = new java.util.concurrent.atomic.AtomicBoolean();
    org.pentaho.di.trans.step.RowAdapter listener = new org.pentaho.di.trans.step.RowAdapter() {
      @Override
      public void rowWrittenEvent( org.pentaho.di.core.row.RowMetaInterface rowMeta, Object[] row )
        throws org.pentaho.di.core.exception.KettleStepException {
        if ( kept.full() ) {
          return;
        }
        try {
          if ( !kept.add( KettleRowOpener.json( rowMeta, row, RunMasks::mask ) ) && stopping.compareAndSet( false, true ) ) {
            // safeStop: the inputs stop and the run finishes as usual. stopAll would end it "Stopped", which Tray
            // reports as a failed run (run_stopped), though a preview with all its rows is a success.
            Thread t = new Thread( () -> safeStop( trans ), "TrayPreviewStop" );
            t.setDaemon( true );
            t.start();
          }
        } catch ( org.pentaho.di.core.exception.KettleValueException
                  | com.fasterxml.jackson.core.JsonProcessingException e ) {
          throw new org.pentaho.di.core.exception.KettleStepException(
            "Tray preview: a value of step '" + step + "' can't be sent", e );
        }
      }
    };
    for ( org.pentaho.di.trans.step.StepInterface copy : trans.findStepInterfaces( step ) ) {
      copy.addRowListener( listener );
    }
  }

  /**
   * {@link Trans#safeStop()}, with each input step marked safe-stopped before it is marked stopped. Trans.stopStep sets
   * them the other way round, and an input step that puts a row in between sees "stopped, not safely" and stops the
   * whole run (BaseStep.putRow calls stopAll), which ends it "Stopped" after all.
   */
  static void safeStop( Trans trans ) {
    java.util.List<org.pentaho.di.trans.step.StepMetaDataCombi> steps = trans.getSteps();
    if ( steps == null ) {
      return;
    }
    for ( org.pentaho.di.trans.step.StepMetaDataCombi combi : steps ) {
      if ( trans.getTransMeta().findPreviousSteps( combi.stepMeta, true ).isEmpty() ) {
        combi.step.setSafeStopped( true );
      }
    }
    trans.safeStop();
  }

  private TrayRunServlet.Started startJob( TrayRunRequest r, Work work, LogLevel logLevel, String carteId,
                                           SimpleLoggingObject logObject )
    throws TrayRunServlet.NotFoundException, KettleException {
    Repository repository = work.repository;
    JobMeta meta;
    if ( work.server != null ) {
      meta = (JobMeta) serverMain( repository, work.variables );
    } else if ( repository == null ) {
      String file = existing( r.path );
      meta = MissingConnectors.load( () -> new JobMeta( file, null ), local( file ), work.variables );
    } else {
      RepositoryDirectoryInterface dir = directory( repository, r.path );
      ObjectId id = repository.getJobId( name( r.path ), dir );
      if ( id == null ) {
        throw new TrayRunServlet.NotFoundException( "no job " + r.path + " in the repository" );
      }
      meta = MissingConnectors.load( () -> repository.loadJob( id, null ), RunCannotStart.Load.REMOTE,
        work.variables );
    }
    RunCannotStart.checkPlugins( meta );
    String[] declared = meta.listParameters();
    for ( Map.Entry<String, String> p : work.parameters.entrySet() ) {
      if ( contains( declared, p.getKey() ) ) {
        try {
          meta.setParameterValue( p.getKey(), p.getValue() );
        } catch ( UnknownParamException e ) {
          meta.setVariable( p.getKey(), p.getValue() );
        }
      } else {
        meta.setVariable( p.getKey(), p.getValue() );
      }
    }

    JobExecutionConfiguration config = new JobExecutionConfiguration();
    config.setLogLevel( logLevel );
    Job job = new Job( repository, meta, logObject );
    // A Job doesn't take variables from its meta when it is built: set them up as Kitchen does.
    job.initializeVariablesFrom( null );
    job.getJobMeta().setInternalKettleVariables( job );
    for ( String v : meta.listVariables() ) {
      job.setVariable( v, meta.getVariable( v ) );
    }
    if ( work.server != null ) {
      ServerRunRepository.fill( repository, job ); // before the parameters, which win
    }
    work.variables.forEach( job::setVariable );
    job.setVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE, r.trayJobId );
    if ( r.memoryLimitMb > 0 ) {
      job.setVariable( MemoryGuard.LIMIT_VARIABLE, Integer.toString( r.memoryLimitMb ) ); // CWDI-444
    }
    job.copyParametersFrom( meta );
    job.activateParameters();
    job.setSocketRepository( sockets );
    if ( work.server != null ) {
      job.addJobListener( new JobAdapter() {
        @Override
        public void jobFinished( Job j ) {
          work.server.ended();
        }
      } );
    }
    // Holds its slot from the moment it is in Carte's list (CWDI-341) until its thread runs it.
    RunEnds.starting( carteId );
    boolean began = false;
    try {
      jobs.addJob( meta.getName(), carteId, job, new JobConfiguration( meta, config ) );
      job.setContainerObjectId( carteId );
      // Live events to Tray (CWDI-209), before the job starts.
      RunEventPusher pusher = pusherFactory.create( r.trayJobId, carteId );
      RunEventAttacher.Detach events = pusher == null ? null : RunEventAttacher.attach( job, pusher );
      try {
        job.start();
        began = true;
        if ( work.server != null ) {
          work.server.started( job::stopAll );
        }
      } catch ( RuntimeException e ) {
        if ( events != null ) {
          events.detach();
        }
        throw e;
      }
    } finally {
      // The job's own thread may take a moment to call it running.
      RunEnds.started( carteId, began ? RunEnds.JOB_START_GRACE_MS : 0 );
    }
    return new TrayRunServlet.Started( carteId, meta.getName() );
  }

  /**
   * The transformation a request names, with its parameters and variables set: the one way a Tray request loads a
   * transformation, for runs and for rows (CWDI-332).
   */
  static TransMeta loadTrans( TrayRunRequest r, Repository repository )
    throws TrayRunServlet.NotFoundException, KettleException {
    return loadTrans( r, repository, r.parameters, r.variables );
  }

  private static TransMeta loadTrans( TrayRunRequest r, Repository repository, Map<String, String> parameters,
                                      Map<String, String> variables )
    throws TrayRunServlet.NotFoundException, KettleException {
    return loadTrans( r, repository, parameters, variables, null );
  }

  /**
   * The repository revision a data service pins (CWDI-510), or null when {@code version} isn't one: a file pipeline is
   * pinned by {@code sha256:} and its bytes, and older bytes can't be loaded.
   */
  static String pinnedRevision( String version ) {
    return version == null || version.isBlank() || version.startsWith( "sha256:" ) ? null : version;
  }

  /**
   * A data service scan's transformation at the repository revision the service pins (CWDI-510), so the scan runs the
   * pipeline the service was published from, with its push-down. A repository that keeps no versions loads its one
   * copy; the scan then compares revisions and runs without push-down when they differ.
   *
   * <p>A revision the repository no longer has fails the scan, naming the revision: running the current pipeline in
   * its place would answer from a pipeline nobody published. The data services server does the same for its own
   * scans.
   */
  static TransMeta loadTransAt( TrayRunRequest r, Repository repository, String revision )
    throws TrayRunServlet.NotFoundException, KettleException {
    try {
      return loadTrans( r, repository, r.parameters, r.variables, revision );
    } catch ( RunCannotStart e ) {
      throw e; // a connector or plugin this worker lacks: the same for every revision
    } catch ( KettleException e ) {
      // Tell a revision that's gone from a pipeline that doesn't load at all: the current one says which.
      loadTrans( r, repository, r.parameters, r.variables, null );
      throw new KettleException( "the service pins revision " + revision + " of " + r.path + ", which the "
        + "repository no longer has; publish the service again" );
    }
  }

  private static TransMeta loadTrans( TrayRunRequest r, Repository repository, Map<String, String> parameters,
                                      Map<String, String> variables, String revision )
    throws TrayRunServlet.NotFoundException, KettleException {
    TransMeta meta;
    if ( repository == null ) {
      String file = existing( r.path );
      meta = MissingConnectors.load( () -> new TransMeta( file ), local( file ), variables );
    } else {
      RepositoryDirectoryInterface dir = directory( repository, r.path );
      ObjectId id = repository.getTransformationID( name( r.path ), dir );
      if ( id == null ) {
        throw new TrayRunServlet.NotFoundException( "no transformation " + r.path + " in the repository" );
      }
      meta = MissingConnectors.load( () -> repository.loadTransformation( id, revision ), RunCannotStart.Load.REMOTE,
        variables );
    }
    return withValues( meta, parameters, variables );
  }

  /** A data service scan that is a run of the Pentaho Server (CWDI-513): its prepared run and main transformation. */
  record ServerTrans( ServerRun run, TransMeta meta ) {
  }

  /**
   * Claims a scan run's package from the Pentaho Server, as for any run of the server, and loads its transformation
   * with the package's values. A scan reads one step of a transformation: a package for a job or a preview is refused.
   * The caller ends the run ({@link ServerRun#ended}) when the read ends; this does when it can't load.
   */
  static ServerTrans serverTrans( TrayRunRequest r, PackageSource packages ) throws KettleException {
    ServerRunPackage p;
    try {
      p = packages.fetch( r );
    } catch ( ServerRunClaim.Unreachable e ) {
      throw new KettleException( "couldn't reach the Pentaho Server for the scan: " + e.getMessage() );
    } catch ( ServerRunPackage.Refused e ) {
      throw new KettleException( "the scan's package was refused: " + e.getMessage() );
    }
    if ( !"transformation".equals( p.kind() ) || p.preview() != null ) {
      throw new KettleException( "the scan's package isn't a transformation to read: refused" );
    }
    ServerRun run;
    try {
      run = ServerRun.prepare( p, ServerRunFiles.inKettleHome( p.workerId() ), new LogChannel( "TrayServerScan" ) );
    } catch ( ServerRunPackage.Refused e ) {
      throw new KettleException( "the scan's package was refused: " + e.getMessage() );
    }
    boolean loaded = false;
    try {
      TransMeta meta = withValues( (TransMeta) serverMain( run.repository, p.variablesOrNone() ), p.parametersOrNone(),
        p.variablesOrNone() );
      loaded = true;
      return new ServerTrans( run, meta );
    } catch ( RunCannotStart e ) {
      throw e.masked(); // while the run's passwords are still known
    } finally {
      if ( !loaded ) {
        run.ended();
      }
    }
  }

  /** The pipeline a run's package names: whatever keeps it from loading is the pipeline's (CWDI-387). */
  private static Object serverMain( Repository repository, Map<String, String> runVariables ) throws KettleException {
    return MissingConnectors.load( () -> ServerRunRepository.main( repository ), RunCannotStart.Load.PACKAGE,
      runVariables );
  }

  /** Sets a transformation's parameters and variables. */
  private static TransMeta withValues( TransMeta meta, Map<String, String> parameters, Map<String, String> variables ) {
    // Same as executeTrans: declared parameters get their values, everything else is a variable. The Trans
    // constructor copies both from the meta and activates the parameters.
    String[] declared = meta.listParameters();
    for ( Map.Entry<String, String> p : parameters.entrySet() ) {
      if ( contains( declared, p.getKey() ) ) {
        try {
          meta.setParameterValue( p.getKey(), p.getValue() );
        } catch ( UnknownParamException e ) {
          meta.setVariable( p.getKey(), p.getValue() );
        }
      } else {
        meta.setVariable( p.getKey(), p.getValue() );
      }
    }
    variables.forEach( meta::setVariable );
    return meta;
  }

  /** Repository sources use the repository this Carte is configured with (carte config {@code <repository>}). */
  private Repository repository( TrayRunRequest r ) throws TrayRunServlet.NotFoundException, KettleException {
    return repository( transformations.getSlaveServerConfig(), r );
  }

  static Repository repository( SlaveServerConfig config, TrayRunRequest r )
    throws TrayRunServlet.NotFoundException, KettleException {
    if ( config == null || Utils.isEmpty( config.getRepositoryId() ) ) {
      throw new TrayRunServlet.NotFoundException( "this Carte has no repository configured" );
    }
    if ( r.repositoryName != null && !r.repositoryName.equals( config.getRepositoryId() ) ) {
      throw new TrayRunServlet.NotFoundException(
        "this Carte uses repository " + config.getRepositoryId() + ", not " + r.repositoryName );
    }
    return config.getRepository();
  }

  private static RepositoryDirectoryInterface directory( Repository repository, String path )
    throws TrayRunServlet.NotFoundException, KettleException {
    int slash = path.lastIndexOf( RepositoryDirectory.DIRECTORY_SEPARATOR );
    String dirPath = slash <= 0 ? "/" : path.substring( 0, slash );
    RepositoryDirectoryInterface dir = repository.loadRepositoryDirectoryTree().findDirectory( dirPath );
    if ( dir == null ) {
      throw new TrayRunServlet.NotFoundException( "no folder " + dirPath + " in the repository" );
    }
    return dir;
  }

  private static String name( String path ) {
    return path.substring( path.lastIndexOf( RepositoryDirectory.DIRECTORY_SEPARATOR ) + 1 );
  }

  /** A file of this worker, or one Kettle fetches from elsewhere (a URL or VFS path), whose errors may be the network's. */
  private static RunCannotStart.Load local( String path ) {
    return path.contains( "://" ) || path.startsWith( "zip:" ) ? RunCannotStart.Load.REMOTE : RunCannotStart.Load.LOCAL_FILE;
  }

  /** A plain local path that doesn't exist is a clear 404; URLs and VFS paths are left to Kettle to resolve. */
  private static String existing( String path ) throws TrayRunServlet.NotFoundException {
    if ( !path.contains( "://" ) && !path.startsWith( "zip:" ) && !new java.io.File( path ).isFile() ) {
      throw new TrayRunServlet.NotFoundException( "no file " + path + " on this worker" );
    }
    return path;
  }

  private static boolean contains( String[] names, String name ) {
    for ( String n : names ) {
      if ( n.equals( name ) ) {
        return true;
      }
    }
    return false;
  }
}
