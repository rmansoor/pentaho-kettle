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

  private static final int MAX_MESSAGE = 500;

  private final String reason;
  private final String plain;

  RunCannotStart( String reason, String plain ) {
    super( plain );
    this.reason = reason;
    this.plain = plain.length() > MAX_MESSAGE ? plain.substring( 0, MAX_MESSAGE ) + "..." : plain;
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
    return new RunCannotStart( reason, RunMasks.mask( plain ) );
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
    if ( from == Load.PACKAGE || from == Load.LOCAL_FILE && e instanceof KettleXMLException ) {
      return new RunCannotStart( CANNOT_LOAD, "the pipeline couldn't be read: " + firstLine( e ) );
    }
    return e;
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
