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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.pentaho.di.core.NotePadMeta;
import org.pentaho.di.core.gui.Point;
import org.pentaho.di.core.plugins.JobEntryPluginType;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.plugins.PluginTypeInterface;
import org.pentaho.di.core.plugins.StepPluginType;
import org.pentaho.di.job.JobHopMeta;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.job.entries.missing.MissingEntry;
import org.pentaho.di.job.entry.JobEntryCopy;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStepData.StepExecutionStatus;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaDataCombi;
import org.pentaho.di.trans.steps.missing.MissingTrans;

/**
 * What Tray may see of a transformation or job (CWDI-247): where things are and how many rows went through.
 * <p>
 * Every field is picked here by name. Kettle's own XML is never used, because it holds settings, SQL, connections and
 * variables; texts are sent as written, without filling in variables. All results are plain maps and lists, so keeping
 * one keeps nothing of the run in memory.
 */
final class RunPicture {

  /** The most steps or entries in one picture. */
  static final int MAX_NODES = 2000;
  static final int MAX_HOPS = 4000;
  static final int MAX_NOTES = 100;
  static final int MAX_NAME = 200;
  private static final int MAX_NOTE = 1000;

  private RunPicture() {
  }

  static Map<String, Object> layout( TransMeta meta ) {
    List<Map<String, Object>> nodes = new ArrayList<>();
    for ( StepMeta step : List.copyOf( meta.getSteps() ) ) {
      if ( nodes.size() == MAX_NODES ) {
        break;
      }
      boolean missing = step.getStepMetaInterface() instanceof MissingTrans;
      String type = missing ? ( (MissingTrans) step.getStepMetaInterface() ).getMissingPluginId() : step.getStepID();
      Map<String, Object> node = node( step.getName(), 0, type, StepPluginType.class, missing, step.getLocation() );
      node.put( "copies", step.getCopies() );
      nodes.add( node );
    }
    List<Map<String, Object>> hops = new ArrayList<>();
    for ( int i = 0; i < meta.nrTransHops() && hops.size() < MAX_HOPS; i++ ) {
      TransHopMeta hop = meta.getTransHop( i );
      StepMeta from = hop.getFromStep();
      StepMeta to = hop.getToStep();
      if ( from != null && to != null ) {
        hops.add( hop( from.getName(), 0, to.getName(), 0, from.isSendingErrorRowsToStep( to ) ? "error" : "normal",
          hop.isEnabled() ) );
      }
    }
    return layout( nodes, hops, meta.getNotes(), meta.nrSteps() > MAX_NODES || meta.nrTransHops() > MAX_HOPS );
  }

  static Map<String, Object> layout( JobMeta meta ) {
    List<Map<String, Object>> nodes = new ArrayList<>();
    for ( JobEntryCopy entry : List.copyOf( meta.getJobCopies() ) ) {
      if ( nodes.size() == MAX_NODES ) {
        break;
      }
      boolean missing = entry.getEntry() instanceof MissingEntry;
      String type = missing ? ( (MissingEntry) entry.getEntry() ).getMissingPluginId()
        : entry.getEntry() == null ? null : entry.getEntry().getPluginId();
      nodes.add( node( entry.getName(), entry.getNr(), type, JobEntryPluginType.class, missing, entry.getLocation() ) );
    }
    List<Map<String, Object>> hops = new ArrayList<>();
    for ( int i = 0; i < meta.nrJobHops() && hops.size() < MAX_HOPS; i++ ) {
      JobHopMeta hop = meta.getJobHop( i );
      JobEntryCopy from = hop.getFromEntry();
      JobEntryCopy to = hop.getToEntry();
      if ( from != null && to != null ) {
        hops.add( hop( from.getName(), from.getNr(), to.getName(), to.getNr(),
          hop.isUnconditional() ? "unconditional" : hop.getEvaluation() ? "success" : "failure", hop.isEnabled() ) );
      }
    }
    return layout( nodes, hops, meta.getNotes(), meta.nrJobEntries() > MAX_NODES || meta.nrJobHops() > MAX_HOPS );
  }

  private static Map<String, Object> layout( List<Map<String, Object>> nodes, List<Map<String, Object>> hops,
                                             List<NotePadMeta> pads, boolean cut ) {
    List<Map<String, Object>> notes = new ArrayList<>();
    for ( NotePadMeta pad : List.copyOf( pads ) ) {
      if ( notes.size() == MAX_NOTES ) {
        break;
      }
      Map<String, Object> note = new LinkedHashMap<>();
      note.put( "text", clip( pad.getNote(), MAX_NOTE ) );
      place( note, pad.getLocation() );
      note.put( "width", pad.getWidth() );
      note.put( "height", pad.getHeight() );
      notes.add( note );
    }
    Map<String, Object> layout = new LinkedHashMap<>();
    layout.put( "nodes", nodes );
    layout.put( "hops", hops );
    layout.put( "notes", notes );
    layout.put( "truncated", cut || pads.size() > MAX_NOTES );
    return layout;
  }

  private static Map<String, Object> node( String name, int copy, String type,
                                           Class<? extends PluginTypeInterface> kind, boolean missing, Point at ) {
    PluginInterface plugin = missing || type == null ? null : PluginRegistry.getInstance().findPluginWithId( kind, type );
    Map<String, Object> node = new LinkedHashMap<>();
    node.put( "name", clip( name, MAX_NAME ) );
    node.put( "copy", copy );
    node.put( "type", clip( type, MAX_NAME ) );
    node.put( "category", plugin == null ? null : clip( plugin.getCategory(), MAX_NAME ) );
    node.put( "missing", missing );
    place( node, at );
    return node;
  }

  private static void place( Map<String, Object> of, Point at ) {
    of.put( "x", at == null ? 0 : at.x );
    of.put( "y", at == null ? 0 : at.y );
  }

  private static Map<String, Object> hop( String from, int fromCopy, String to, int toCopy, String kind, boolean enabled ) {
    Map<String, Object> hop = new LinkedHashMap<>();
    hop.put( "from", clip( from, MAX_NAME ) );
    hop.put( "fromCopy", fromCopy );
    hop.put( "to", clip( to, MAX_NAME ) );
    hop.put( "toCopy", toCopy );
    hop.put( "kind", kind );
    hop.put( "enabled", enabled );
    return hop;
  }

  /** One row per step, its copies added up. Empty until the steps have been made. */
  static List<Map<String, Object>> steps( Trans trans ) {
    List<StepMetaDataCombi> made = trans.getSteps();
    if ( made == null ) {
      return List.of();
    }
    Map<String, List<StepInterface>> byName = new LinkedHashMap<>();
    // By index: the list still grows while the transformation is being prepared.
    for ( int i = 0; i < made.size(); i++ ) {
      StepMetaDataCombi combi = made.get( i );
      if ( combi != null && combi.step != null && ( byName.size() < MAX_NODES || byName.containsKey( combi.stepname ) ) ) {
        byName.computeIfAbsent( combi.stepname, n -> new ArrayList<>() ).add( combi.step );
      }
    }
    List<Map<String, Object>> rows = new ArrayList<>();
    byName.forEach( ( name, copies ) -> rows.add( step( name, copies ) ) );
    return rows;
  }

  private static Map<String, Object> step( String name, List<StepInterface> copies ) {
    long read = 0;
    long written = 0;
    long input = 0;
    long output = 0;
    long updated = 0;
    long rejected = 0;
    long errors = 0;
    long ms = 0;
    for ( StepInterface s : copies ) {
      read += s.getLinesRead();
      written += s.getLinesWritten();
      input += s.getLinesInput();
      output += s.getLinesOutput();
      updated += s.getLinesUpdated();
      rejected += s.getLinesRejected();
      errors += s.getErrors();
      ms = Math.max( ms, s.getRuntime() ); // copies run side by side
    }
    // As Kettle counts speed (StepStatus): the larger of what came in and what went out.
    long rows = Math.max( Math.max( input, read ), Math.max( output + updated, written + rejected ) );
    Map<String, Object> row = new LinkedHashMap<>();
    row.put( "name", clip( name, MAX_NAME ) );
    row.put( "state", state( copies, errors ) );
    row.put( "read", read );
    row.put( "written", written );
    row.put( "input", input );
    row.put( "output", output );
    row.put( "updated", updated );
    row.put( "rejected", rejected );
    row.put( "errors", errors );
    row.put( "ms", ms );
    row.put( "rowsPerSecond", ms <= 0 ? null : Math.round( rows * 1000.0 / ms ) );
    return row;
  }

  private static String state( List<StepInterface> copies, long errors ) {
    if ( errors > 0 ) {
      return "failed";
    }
    boolean waiting = true;
    boolean ended = true;
    boolean stopped = false;
    boolean paused = false;
    for ( StepInterface s : copies ) {
      StepExecutionStatus status = s.getStatus();
      waiting &= status == StepExecutionStatus.STATUS_EMPTY || status == StepExecutionStatus.STATUS_INIT;
      boolean halted = status == StepExecutionStatus.STATUS_STOPPED || status == StepExecutionStatus.STATUS_HALTED;
      ended &= halted || status == StepExecutionStatus.STATUS_FINISHED || status == StepExecutionStatus.STATUS_DISPOSED;
      stopped |= halted;
      paused |= status == StepExecutionStatus.STATUS_PAUSED;
    }
    return ended ? stopped ? "stopped" : "finished" : waiting ? "waiting" : paused ? "paused" : "running";
  }

  static String state( Trans trans ) {
    if ( trans.isFinishedOrStopped() ) {
      return trans.getErrors() > 0 ? "failed" : trans.isStopped() ? "stopped" : "finished";
    }
    return trans.isPaused() ? "paused" : trans.isRunning() ? "running" : "waiting";
  }

  /** At most {@code max} characters, never half of a surrogate pair. */
  static String clip( String s, int max ) {
    if ( s == null || s.length() <= max ) {
      return s;
    }
    return s.substring( 0, Character.isHighSurrogate( s.charAt( max - 1 ) ) ? max - 1 : max );
  }
}
