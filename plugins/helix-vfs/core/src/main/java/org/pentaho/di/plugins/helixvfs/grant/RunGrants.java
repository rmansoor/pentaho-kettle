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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * The VFS run grants of the runs on this worker (CWBA-741): one {@link RunGrantClient} per run, made from the run's
 * variables the first time one of its steps opens a {@code vfsc://} file, and dropped when the run's top-level
 * transformation or job ends.
 *
 * <p>The server mints one grant per kind (decided 12-22): this plugin binds only {@value #VAR_GRANT}, which covers the
 * run's VFS connections, so a connector plugin binding the run's other grant never uses this one up. The grant is read
 * from the step's own variables, which Kettle hands to {@code vfsc} through the file system options; never from a
 * global. Neither the grant nor the client is ever logged.
 *
 * <p>A run is known by its key: the run's id and a hash of its grant together, so two runs never share a client,
 * even with the same id, and everything kept for a run (its client, its file systems) is found by that key only.
 */
public final class RunGrants {

  public static final String VAR_GRANT = "HELIX_RUN_GRANT_VFS";
  public static final String VAR_SERVER = "HELIX_SERVER_URL";
  public static final String VAR_RUN = "HELIX_RUN_ID";
  /** A run is forgotten this long after it was first seen, if its end was never seen. */
  static final long FORGET_AFTER_MS = 25L * 60 * 60 * 1000;

  private record Held( RunGrantClient client, long since ) {
  }

  private static final String KEY_SEPARATOR = "/";
  private static final Map<String, Held> RUNS = new ConcurrentHashMap<>();
  private static final List<Consumer<String>> FORGOTTEN = new CopyOnWriteArrayList<>();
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

  /**
   * The key of the run these variables belong to, its grant client made if needed; empty when the run has no VFS
   * grant. The key is the run's id and a hash of the grant, never the grant itself.
   */
  public static Optional<String> register( VariableSpace variables ) {
    if ( !carried( variables ) ) {
      return Optional.empty();
    }
    String grant = variables.getVariable( VAR_GRANT );
    String key = variables.getVariable( VAR_RUN ) + KEY_SEPARATOR + hash( grant );
    forgetOld();
    RUNS.computeIfAbsent( key, k -> new Held( clients.apply( variables.getVariable( VAR_SERVER ), grant ),
      System.currentTimeMillis() ) );
    return Optional.of( key );
  }

  /** The grant client of a run, by its key. */
  public static Optional<RunGrantClient> client( String key ) {
    Held h = key == null ? null : RUNS.get( key );
    return h == null ? Optional.empty() : Optional.of( h.client() );
  }

  /** Called with each key of a run that ended or was forgotten, after its client is dropped. */
  static void onForget( Consumer<String> listener ) {
    FORGOTTEN.add( listener );
  }

  /** Forgets every key of the run with this id. */
  static void finished( String runId ) {
    if ( runId != null ) {
      String prefix = runId + KEY_SEPARATOR;
      List.copyOf( RUNS.keySet() ).stream().filter( k -> k.startsWith( prefix ) ).forEach( RunGrants::forget );
    }
  }

  private static void forget( String key ) {
    if ( RUNS.remove( key ) != null ) {
      FORGOTTEN.forEach( l -> l.accept( key ) );
    }
  }

  static String hash( String grant ) {
    try {
      byte[] d = MessageDigest.getInstance( "SHA-256" ).digest( grant.getBytes( StandardCharsets.UTF_8 ) );
      return HexFormat.of().formatHex( d, 0, 16 );
    } catch ( NoSuchAlgorithmException e ) {
      throw new IllegalStateException( e );
    }
  }

  private static void forgetOld() {
    long now = System.currentTimeMillis();
    RUNS.entrySet().stream().filter( e -> now - e.getValue().since() > FORGET_AFTER_MS ).map( Map.Entry::getKey ).toList()
      .forEach( RunGrants::forget );
  }

  /** For tests: how clients are made, and how many runs are held. */
  static void clientsForTests( BiFunction<String, String, RunGrantClient> make ) {
    clients = make == null ? RunGrantClient::new : make;
    List.copyOf( RUNS.keySet() ).forEach( RunGrants::forget );
  }

  public static int size() {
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
