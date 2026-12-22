/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/
package org.pentaho.di.plugins.helixvfs.grant;

import org.apache.commons.vfs2.FileSystemOptions;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.helix.grants.RunGrantClient;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/**
 * The VFS run grants of the runs on this worker (CWBA-741): one {@link RunGrantClient} per run, made from the run's
 * variables the first time one of its steps opens a {@code vfsc://} file, and dropped when the run's top-level
 * transformation or job ends.
 *
 * <p>The server mints one grant per kind (decided 12-22): this plugin binds only {@value #VAR_GRANT}, which covers the
 * run's VFS connections, so a connector plugin binding the run's other grant never uses this one up. The grant is read
 * from the step's own variables, which Kettle hands to {@code vfsc} through the file system options; never from a
 * global. Neither the grant nor the client is ever logged.
 */
public final class RunGrants {

  public static final String VAR_GRANT = "HELIX_RUN_GRANT_VFS";
  public static final String VAR_SERVER = "HELIX_SERVER_URL";
  public static final String VAR_RUN = "HELIX_RUN_ID";
  /** A run is forgotten this long after it was first seen, if its end was never seen. */
  static final long FORGET_AFTER_MS = 25L * 60 * 60 * 1000;

  private record Held( RunGrantClient client, long since ) {
  }

  private static final Map<String, Held> RUNS = new ConcurrentHashMap<>();
  private static volatile BiFunction<String, String, RunGrantClient> clients = RunGrantClient::new;

  private RunGrants() {
  }

  /** The step's variables, as Kettle put them in the options of a {@code vfsc} file; null when there are none. */
  public static VariableSpace variables( FileSystemOptions options ) {
    if ( options == null ) {
      return null;
    }
    Object v = KettleGenericFileSystemConfigBuilder.getInstance().getVariableSpace( options );
    return v instanceof VariableSpace ? (VariableSpace) v : null;
  }

  /** Whether these variables belong to a run that carries a VFS grant. */
  public static boolean carried( VariableSpace variables ) {
    return variables != null && usable( variables.getVariable( VAR_RUN ) ) && usable( variables.getVariable( VAR_GRANT ) )
      && usable( variables.getVariable( VAR_SERVER ) );
  }

  private static boolean usable( String value ) {
    return value != null && !value.isBlank() && !value.startsWith( "${" );
  }

  /** The grant client of the run these variables belong to; empty when the run has no VFS grant. */
  public static Optional<String> register( VariableSpace variables ) {
    if ( !carried( variables ) ) {
      return Optional.empty();
    }
    String run = variables.getVariable( VAR_RUN );
    forgetOld();
    RUNS.computeIfAbsent( run, r -> new Held( clients.apply( variables.getVariable( VAR_SERVER ),
      variables.getVariable( VAR_GRANT ) ), System.currentTimeMillis() ) );
    return Optional.of( run );
  }

  /** The grant client of a run, by its id. */
  public static Optional<RunGrantClient> client( String runId ) {
    Held h = runId == null ? null : RUNS.get( runId );
    return h == null ? Optional.empty() : Optional.of( h.client() );
  }

  static void finished( String runId ) {
    if ( runId != null ) {
      RUNS.remove( runId );
    }
  }

  private static void forgetOld() {
    long now = System.currentTimeMillis();
    RUNS.values().removeIf( h -> now - h.since() > FORGET_AFTER_MS );
  }

  /** For tests: how clients are made, and how many runs are held. */
  static void clientsForTests( BiFunction<String, String, RunGrantClient> make ) {
    clients = make == null ? RunGrantClient::new : make;
    RUNS.clear();
  }

  static int size() {
    return RUNS.size();
  }

  /** When the run's top-level transformation finishes. */
  @ExtensionPoint( id = "HelixVfsRunGrantTransFinish", extensionPointId = "TransformationFinish",
    description = "Helix VFS: drops the run's VFS grant when the run ends" )
  public static class OnTransFinish implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof Trans trans && trans.getParentJob() == null && trans.getParentTrans() == null ) {
        finished( trans.getVariable( VAR_RUN ) );
      }
    }
  }

  /** When the run's top-level job finishes. */
  @ExtensionPoint( id = "HelixVfsRunGrantJobFinish", extensionPointId = "JobFinish",
    description = "Helix VFS: drops the run's VFS grant when the run ends" )
  public static class OnJobFinish implements ExtensionPointInterface {
    @Override
    public void callExtensionPoint( LogChannelInterface log, Object object ) {
      if ( object instanceof Job job && job.getParentJob() == null && job.getParentTrans() == null ) {
        finished( job.getVariable( VAR_RUN ) );
      }
    }
  }
}
