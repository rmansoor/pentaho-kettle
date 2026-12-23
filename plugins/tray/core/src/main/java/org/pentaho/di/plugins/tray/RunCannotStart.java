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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleMissingPluginsException;
import org.pentaho.di.core.exception.KettleXMLException;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.job.entries.missing.MissingEntry;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMetaDataCombi;
import org.pentaho.di.trans.step.BaseStepData.StepExecutionStatus;
import org.pentaho.di.trans.steps.missing.MissingTrans;

/**
 * The pipeline itself can't start on this worker (CWDI-387): a step or entry has no plugin here, the pipeline can't be
 * read, or a step failed to initialize. Trying again won't help, so the worker answers 422 {@code cannot_start} with
 * one of the reasons below, and Tray fails the job at once instead of putting it back in the queue. Everything else
 * that keeps a run from starting is still the worker's problem, and another worker may be tried.
 */
public final class RunCannotStart extends KettleException {
  private static final long serialVersionUID = 1L;

  /** A step or job entry has no plugin on this worker. */
  public static final String MISSING_PLUGIN = "start_missing_plugin";
  /** The pipeline couldn't be read. */
  public static final String CANNOT_LOAD = "start_cannot_load";
  /** One or more steps failed to initialize; the worker's log says why. */
  public static final String STEPS_FAILED = "start_steps_failed";
  /**
   * A connection's connector type isn't on this worker (CWBA-817): its plugin is turned off or removed on the server, so
   * the worker took the type back. {@link #types()} names the types.
   */
  public static final String CONNECTOR_OFF = "start_connector_off";
  /**
   * A connection's connector type isn't on this worker, and the worker couldn't fetch it from the run's server
   * (CWBA-818): for example the grant covers no connection of that type, plain http isn't allowed, or a file failed its
   * check. {@link #types()} names the types; the worker's log and the job's error say why.
   */
  public static final String CONNECTOR_UNAVAILABLE = "start_connector_unavailable";

  /** Kettle's words for a database type it has no plugin for; the id is all that is kept. */
  private static final Pattern NO_DATABASE_TYPE =
    Pattern.compile( "database type with plugin id \\[([A-Za-z0-9][A-Za-z0-9._-]{0,127})\\] couldn't be found" );
  /** The ids the server's connectors get on a worker (helix-connectors-kettle). */
  private static final Pattern CONNECTOR_TYPE = Pattern.compile( "CONNECTOR_[A-Z0-9_]{1,64}" );

  private static final int MAX_MESSAGE = 500;

  private final String reason;
  private final String plain;
  private final List<String> types;

  RunCannotStart( String reason, String plain ) {
    this( reason, plain, List.of() );
  }

  RunCannotStart( String reason, String plain, List<String> types ) {
    super( plain );
    this.reason = reason;
    this.plain = plain.length() > MAX_MESSAGE ? plain.substring( 0, MAX_MESSAGE ) + "..." : plain;
    this.types = List.copyOf( types );
  }

  /**
   * For {@link #CONNECTOR_OFF} and {@link #CONNECTOR_UNAVAILABLE}: the connector types the run needs and this worker
   * doesn't have; else empty.
   */
  public List<String> types() {
    return types;
  }

  /** One of {@link #MISSING_PLUGIN}, {@link #CANNOT_LOAD} or {@link #STEPS_FAILED}. */
  public String reason() {
    return reason;
  }

  /** One plain sentence, without Kettle's line breaks and stack. */
  public String plain() {
    return plain;
  }

  /** The same, with the run's passwords hidden: called while the run's masks are still in place. */
  RunCannotStart masked() {
    return new RunCannotStart( reason, RunMasks.mask( plain ), types );
  }

  /** Which errors of a load are the pipeline's, besides a missing plugin, which always is. */
  enum Load {
    /** A run's package: every error is the pipeline's. */
    PACKAGE,
    /** A file of this worker: Kettle's XML errors are the pipeline's. */
    LOCAL_FILE,
    /** A repository or a remote file: only a missing plugin, since the rest may be the connection's. */
    REMOTE
  }

  /** Of a failed load: a missing plugin, a pipeline that can't be read, or else {@code e} itself. */
  static KettleException ofLoad( KettleException e, Load from ) {
    if ( e instanceof RunCannotStart ) {
      return e;
    }
    for ( Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause() ) {
      if ( t instanceof KettleMissingPluginsException m && !m.getMissingPluginDetailsList().isEmpty() ) {
        List<String> ids = new ArrayList<>();
        m.getMissingPluginDetailsList().forEach( d -> ids.add( d.pluginId ) );
        return new RunCannotStart( MISSING_PLUGIN, "this worker has no plugin " + String.join( ", ", ids ) );
      }
    }
    RunCannotStart noType = noDatabaseType( e );
    if ( noType != null ) {
      return noType;
    }
    if ( from == Load.PACKAGE || from == Load.LOCAL_FILE && e instanceof KettleXMLException ) {
      return new RunCannotStart( CANNOT_LOAD, "the pipeline couldn't be read: " + firstLine( e ) );
    }
    return e;
  }

  /**
   * A connection whose database type has no plugin here: a connector type the worker took back (CWBA-817), or another
   * missing database plugin. Null when the load failed for another reason.
   */
  static RunCannotStart noDatabaseType( Throwable e ) {
    List<String> connectors = new ArrayList<>();
    List<String> others = new ArrayList<>();
    for ( Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause() ) {
      String m = t instanceof KettleException k ? k.getSuperMessage() : t.getMessage();
      if ( m == null ) {
        continue;
      }
      Matcher found = NO_DATABASE_TYPE.matcher( m );
      while ( found.find() ) {
        String id = found.group( 1 );
        List<String> into = CONNECTOR_TYPE.matcher( id ).matches() ? connectors : others;
        if ( !into.contains( id ) ) {
          into.add( id );
        }
      }
    }
    if ( !connectors.isEmpty() ) {
      return new RunCannotStart( CONNECTOR_OFF, "this worker has no connector type " + String.join( ", ", connectors )
        + ": its plugin is turned off or removed on the server", connectors );
    }
    if ( !others.isEmpty() ) {
      return new RunCannotStart( MISSING_PLUGIN, "this worker has no database type " + String.join( ", ", others ) );
    }
    return null;
  }

  /**
   * Connector types this worker lacks and couldn't fetch from the run's server (CWBA-802): {@link #CONNECTOR_OFF} when
   * the server has each one's plugin turned off or being removed, else {@link #CONNECTOR_UNAVAILABLE} with the reasons.
   *
   * @param why type to why it couldn't be had, one sentence each
   */
  static RunCannotStart connectorsUnavailable( List<String> types, java.util.Map<String, String> why ) {
    boolean off = types.stream().allMatch( t -> MissingConnectors.NOT_IN_USE.equals( why.get( t ) ) );
    if ( off ) {
      return new RunCannotStart( CONNECTOR_OFF, "this worker has no connector type " + String.join( ", ", types )
        + ": its plugin is turned off or removed on the server", types );
    }
    List<String> parts = new ArrayList<>();
    for ( String t : types ) {
      parts.add( t + " (" + why.getOrDefault( t, "it couldn't be fetched" ) + ")" );
    }
    return new RunCannotStart( CONNECTOR_UNAVAILABLE, "this worker has no connector type " + String.join( ", ", parts )
      + " and couldn't fetch it from the run's server", types );
  }

  /** Steps or entries loaded as placeholders because their plugin isn't installed here. */
  static void checkPlugins( TransMeta meta ) throws RunCannotStart {
    if ( meta.hasMissingPlugins() ) {
      List<String> named = new ArrayList<>();
      for ( MissingTrans m : meta.getMissingTrans() ) {
        named.add( "'" + m.getStepName() + "' (" + m.getMissingPluginId() + ")" );
      }
      throw new RunCannotStart( MISSING_PLUGIN, "this worker has no plugin for the step " + String.join( ", ", named ) );
    }
  }

  static void checkPlugins( JobMeta meta ) throws RunCannotStart {
    if ( meta.hasMissingPlugins() ) {
      List<String> named = new ArrayList<>();
      for ( MissingEntry m : meta.getMissingEntries() ) {
        named.add( "'" + m.getName() + "' (" + m.getMissingPluginId() + ")" );
      }
      throw new RunCannotStart( MISSING_PLUGIN, "this worker has no plugin for the entry " + String.join( ", ", named ) );
    }
  }

  /** After {@link Trans#prepareExecution}: the steps whose initialization failed. */
  static RunCannotStart stepsFailed( Trans trans ) {
    List<String> names = new ArrayList<>();
    if ( trans.getSteps() != null ) {
      for ( StepMetaDataCombi c : trans.getSteps() ) {
        if ( c.data != null && c.data.getStatus() == StepExecutionStatus.STATUS_STOPPED && !names.contains( c.stepname ) ) {
          names.add( c.stepname );
        }
      }
    }
    return new RunCannotStart( STEPS_FAILED, names.isEmpty()
      ? "a step couldn't initialize; the worker's log says why"
      : "the step " + String.join( ", ", names.stream().map( n -> "'" + n + "'" ).toList() )
        + " couldn't initialize; the worker's log says why" );
  }

  private static String firstLine( Throwable e ) {
    Throwable deepest = e;
    while ( deepest.getCause() != null && deepest.getCause() != deepest ) {
      deepest = deepest.getCause();
    }
    String m = deepest instanceof KettleException k ? k.getSuperMessage() : deepest.getMessage();
    if ( m == null || m.isBlank() ) {
      m = e instanceof KettleException k ? k.getSuperMessage() : e.getMessage();
    }
    if ( m == null || m.isBlank() ) {
      return deepest.getClass().getSimpleName();
    }
    for ( String line : m.split( "\\R" ) ) {
      if ( !line.isBlank() ) {
        return line.trim();
      }
    }
    return deepest.getClass().getSimpleName();
  }
}
