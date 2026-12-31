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
import org.pentaho.di.core.logging.LogChannel;

/**
 * Logging limits for a Tray worker (CWDI-642). Kettle's own defaults let a job's {@code Result} log text grow without
 * end and keep ended runs in Carte for a day; a job loop then runs the worker out of memory. A worker that registers
 * with Tray therefore starts with these limits, each only where the administrator hasn't set it (in
 * {@code kettle.properties} or as a {@code -D} option, which both end up as system properties):
 * <ul>
 *   <li>{@code KETTLE_MAX_LOG_BUFFER_SIZE_MB=4}: each {@code Result}'s copy of the log keeps its last ~1 M characters;</li>
 *   <li>{@code KETTLE_MAX_LOG_SIZE_IN_LINES=50000} and {@code KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES=240}: the shared log
 *       buffer (about 14 MB at most);</li>
 *   <li>{@code KETTLE_MAX_JOB_TRACKER_SIZE=500} and {@code KETTLE_MAX_JOB_ENTRIES_LOGGED=500}: a job's history;</li>
 *   <li>{@code KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES=60}: ended runs leave Carte after an hour, not a day (a Carte
 *       configuration's {@code object_timeout_minutes} still wins).</li>
 * </ul>
 * It runs while Kettle starts, after {@code kettle.properties} is read and before Carte sizes its log buffer and starts
 * its purge timer, so every one of them takes effect. {@code TRAY_LOGGING_DEFAULTS=false} turns it off.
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
    d.put( Const.KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES, "240" );
    d.put( Const.KETTLE_MAX_JOB_TRACKER_SIZE, "500" );
    d.put( Const.KETTLE_MAX_JOB_ENTRIES_LOGGED, "500" );
    d.put( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES, "60" );
    DEFAULTS = java.util.Collections.unmodifiableMap( d );
  }

  @Override
  public void onEnvironmentInit() {
    if ( !applies( System.getenv() ) ) {
      return;
    }
    List<String> report = apply( System.getProperties() );
    new LogChannel( "Tray" ).logBasic( "Logging limits of this worker (CWDI-642): " + String.join( ", ", report ) );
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
