/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.annotations.KettleLifecyclePlugin;
import org.pentaho.di.core.lifecycle.KettleLifecycleListener;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.www.CarteSingleton;
import org.pentaho.di.www.SlaveServerConfig;

/**
 * Logging limits for a Tray worker (CWDI-642). Kettle's own defaults let a job's {@code Result} log text grow without
 * end and keep ended runs in Carte for a day; a job loop then runs the worker out of memory. A worker that registers
 * with Tray therefore starts with these limits, each only where the administrator hasn't set it (in
 * {@code kettle.properties} or as a {@code -D} option, which both end up as system properties):
 * <ul>
 *   <li>{@code KETTLE_MAX_LOG_BUFFER_SIZE_MB=4}: each {@code Result}'s copy of the log keeps its last ~1 M characters;</li>
 *   <li>{@code KETTLE_MAX_LOG_SIZE_IN_LINES=50000} and {@code KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES=240}: the shared log
 *       buffer (about 14 MB at most);</li>
 *   <li>{@code KETTLE_MAX_LOG_LINES_PER_RUN=20000} (CWDI-650): one run keeps at most that many of those lines; past it
 *       its own oldest lines leave first (into its run log file), so a Debug run no longer pushes out the other runs'
 *       lines;</li>
 *   <li>{@code KETTLE_MAX_JOB_TRACKER_SIZE=500} and {@code KETTLE_MAX_JOB_ENTRIES_LOGGED=500}: a job's history;</li>
 *   <li>{@code KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES=60}: ended runs leave Carte after an hour, not a day (a Carte
 *       configuration's {@code object_timeout_minutes} still wins);</li>
 *   <li>{@code KETTLE_DISCARD_CHILD_LOG=Y} (CWDI-655): what a job's Transformation and Job entries ran leaves the
 *       buffer when the entry ends; its lines are kept in the run's log file ({@link ChildLogSpill}). With the log
 *       files off ({@code TRAY_RUN_LOG_FILE_HOURS=0}) it goes back to {@code N}, unless it is yours.</li>
 * </ul>
 * It runs while Kettle starts ({@code KettleEnvironment.init}, lifecycle listeners), after {@code kettle.properties} is
 * read. The log buffer was already sized by {@code KettleClientEnvironment.init}, so it sizes it again; Carte then sizes
 * it once more and starts its purge timer from these values, so every one of them takes effect. {@code TRAY_LOGGING_DEFAULTS=false} turns it off.
 * <p>
 * At that point only the environment says whether this Carte is a Tray worker (every worker package sets
 * {@code TRAY_ENABLED} or {@code TRAY_URL} there). A Carte whose Tray settings are only in its configuration file is
 * known to be a worker once Carte has started: {@link #ensure} then applies the limits, sizes the log buffer again and
 * adds a purge timer with the shorter object timeout.
 */
@KettleLifecyclePlugin( id = TrayLoggingDefaults.ID, name = "Tray worker logging limits" )
public class TrayLoggingDefaults implements KettleLifecycleListener {

  public static final String ID = "TrayLoggingDefaults";
  /** {@code false} leaves Kettle's own defaults. */
  static final String SWITCH = "TRAY_LOGGING_DEFAULTS";

  /** The limits, in the order they are reported. */
  static final Map<String, String> DEFAULTS;

  static {
    Map<String, String> d = new LinkedHashMap<>();
    d.put( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB, "4" );
    d.put( Const.KETTLE_MAX_LOG_SIZE_IN_LINES, "50000" );
    d.put( Const.KETTLE_MAX_LOG_LINES_PER_RUN, "20000" );
    d.put( Const.KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES, "240" );
    d.put( Const.KETTLE_MAX_JOB_TRACKER_SIZE, "500" );
    d.put( Const.KETTLE_MAX_JOB_ENTRIES_LOGGED, "500" );
    d.put( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES, "60" );
    d.put( Const.KETTLE_DISCARD_CHILD_LOG, "Y" );
    DEFAULTS = java.util.Collections.unmodifiableMap( d );
  }

  /** The limits set here, not by the administrator. */
  private static final java.util.Set<String> SET_HERE = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * With the log files off, a child's lines would be lost when they leave the buffer: {@code KETTLE_DISCARD_CHILD_LOG}
   * goes back to {@code N} if it was set here (CWDI-655).
   */
  static void keepChildLog( LogChannelInterface log ) {
    if ( SET_HERE.remove( Const.KETTLE_DISCARD_CHILD_LOG ) ) {
      System.setProperty( Const.KETTLE_DISCARD_CHILD_LOG, "N" );
      if ( log != null ) {
        log.logBasic( Const.KETTLE_DISCARD_CHILD_LOG + "=N: without run log files a child's lines stay in the buffer" );
      }
    }
  }

  /** Whether the limits were applied in this process already. */
  private static volatile boolean applied;

  /** The process environment; tests replace it. */
  static java.util.function.Supplier<Map<String, String>> environment = System::getenv;

  @Override
  public void onEnvironmentInit() {
    if ( !applies( environment.get() ) ) {
      return;
    }
    List<String> report = apply( System.getProperties() );
    applied = true;
    // KettleClientEnvironment sized the log buffer before kettle.properties' limits were known to us: size it again now.
    // Carte sizes it once more when it starts (from these values, unless its configuration has max_log_lines).
    KettleLogStore.init();
    new LogChannel( "Tray" ).logBasic( "Logging limits of this worker (CWDI-642): " + String.join( ", ", report ) );
  }

  /**
   * For a Carte that turned out to be a Tray worker only once started (its Tray settings are in its configuration file):
   * applies the limits now, unless they were applied at start or switched off.
   */
  static synchronized void ensure( LogChannelInterface log, SlaveServerConfig config, Map<String, String> env ) {
    if ( applied || config == null || "false".equalsIgnoreCase( trim( env.get( SWITCH ) ) ) ) {
      return;
    }
    boolean timeoutUnset = trim( System.getProperty( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES ) ) == null;
    List<String> report = apply( System.getProperties() );
    applied = true;
    // the buffer was sized from the old values: size it again (Carte's own max_log_lines still wins)
    KettleLogStore.init( config.getMaxLogLines(), config.getMaxLogTimeoutMinutes() );
    if ( timeoutUnset && config.getObjectTimeoutMinutes() <= 0 ) {
      // Carte's purge timer started with Kettle's 1,440 minutes: add one with the worker's
      CarteSingleton.installPurgeTimer( config, log, CarteSingleton.getInstance().getTransformationMap(),
        CarteSingleton.getInstance().getJobMap() );
    }
    log.logBasic( "Logging limits of this worker (CWDI-642, from Carte's configuration): " + String.join( ", ", report ) );
  }

  /** For tests. */
  static void reset() {
    applied = false;
    SET_HERE.clear();
  }

  @Override
  public void onEnvironmentShutdown() {
    // nothing to undo
  }

  /** Whether this process is a Tray worker that wants the limits: Tray is on and the switch isn't off. */
  static boolean applies( Map<String, String> env ) {
    if ( "false".equalsIgnoreCase( trim( env.get( SWITCH ) ) ) ) {
      return false;
    }
    String enabled = trim( env.get( TrayConfig.ENV_ENABLED ) );
    if ( enabled != null ) {
      return "true".equalsIgnoreCase( enabled ) || "Y".equalsIgnoreCase( enabled );
    }
    return trim( env.get( TrayConfig.ENV_URL ) ) != null;
  }

  /**
   * Sets each limit that has no value yet.
   *
   * @return one entry per limit, {@code NAME=value}, followed by {@code (set here)} or {@code (yours)}
   */
  static List<String> apply( Properties system ) {
    List<String> report = new ArrayList<>();
    for ( Map.Entry<String, String> e : DEFAULTS.entrySet() ) {
      String current = trim( system.getProperty( e.getKey() ) );
      if ( current == null ) {
        system.setProperty( e.getKey(), e.getValue() );
        if ( system == System.getProperties() ) {
          SET_HERE.add( e.getKey() );
        }
        report.add( e.getKey() + "=" + e.getValue() + " (set here)" );
      } else {
        report.add( e.getKey() + "=" + current + " (yours)" );
      }
    }
    return report;
  }

  private static String trim( String s ) {
    if ( s == null ) {
      return null;
    }
    String t = s.trim();
    return t.isEmpty() ? null : t;
  }
}
