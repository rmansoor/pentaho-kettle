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

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobAdapter;
import org.pentaho.di.job.JobEntryListener;
import org.pentaho.di.job.entries.job.JobEntryJob;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.job.entry.JobEntryCopy;
import org.pentaho.di.job.entry.JobEntryInterface;
import org.pentaho.di.trans.Trans;

/**
 * Follows the entries of every job on this Carte, whoever started it, and the transformations and jobs they run
 * (CWDI-247). Kettle forgets a sub-run when its entry ends, so its last figures are kept here.
 * <p>
 * What is kept is {@link RunPicture}'s plain maps. A transformation or job itself is only held while its entry runs, as
 * Kettle holds it then too. There is one limit for all runs together, the oldest go first, and everything of a run goes
 * when Carte drops the run ({@link #retain}).
 * <p>
 * A place in a run is the path of entries that leads there, each with its name and copy number. An entry that runs
 * several times, in a loop or once per row, shows its latest execution.
 */
final class SubRuns implements JobEntryListener {

  /** The most kept for ended sub-runs, all runs together, in units of roughly 500 bytes: see {@link #weightOf}. */
  static final int MAX_KEPT = 20_000;
  private static final Set<String> ENDED = Set.of( "finished", "failed", "stopped" );
  private static final AtomicBoolean SAID = new AtomicBoolean();

  record Part( String name, int copy ) {
  }

  private record Place( String runId, List<Part> path ) {
  }

  /** A transformation or job in a run, as it is or last was. */
  private static final class Level {
    final String kind;
    /** Only while its entry runs. */
    JobEntryInterface live;
    Map<String, Object> layout;
    String state = "running";
    List<Map<String, Object>> steps = List.of();
    final Map<Part, Map<String, Object>> entries = new LinkedHashMap<>();
    /** The entries that ended since one last started. */
    final Set<Part> afterLastStart = new HashSet<>();
    int number = 1;
    final Instant started = Instant.now();
    Instant ended;
    int weight;

    Level( String kind ) {
      this.kind = kind;
    }
  }

  private final Map<String, Map<List<Part>, Level>> runs = new HashMap<>();
  /** The jobs that are running. */
  private final Map<Job, Place> places = new WeakHashMap<>();
  /** Ended sub-runs, oldest first. */
  private final Set<Place> kept = new LinkedHashSet<>();
  private final int maxKept;
  private int weight;

  SubRuns( int maxKept ) {
    this.maxKept = maxKept;
  }

  /**
   * Follows a job that is about to start.
   *
   * @param held the job Carte holds under an id, or null. Only those are followed, and what they start: a job that a
   *             step runs has its parent's id but no place in it.
   */
  synchronized void follow( Job job, Function<String, Job> held ) {
    String runId = job.getContainerObjectId();
    Place place = job.getParentJob() != null ? placeOfSubJob( job )
      : runId != null && held.apply( runId ) == job ? new Place( runId, List.of() ) : null;
    if ( place == null ) {
      return;
    }
    Level level = level( place );
    if ( level == null ) {
      level = new Level( "job" );
      runs.computeIfAbsent( place.runId(), id -> new HashMap<>() ).put( place.path(), level );
    }
    level.layout = RunPicture.layout( job.getJobMeta() );
    level.state = "running";
    level.entries.clear(); // once per row: a new job for the same entry
    forgetBelow( place );
    places.put( job, place );
    if ( !job.getJobEntryListeners().contains( this ) ) { // an interactive sub-job gets its parent's
      job.addJobEntryListener( this );
    }
    job.addJobListener( new JobAdapter() {
      @Override
      public void jobFinished( Job ended ) {
        quietly( () -> finished( ended ) );
      }
    } );
  }

  private Place placeOfSubJob( Job job ) {
    Place parent = places.get( job.getParentJob() );
    Map<List<Part>, Level> run = parent == null ? null : runs.get( parent.runId() );
    if ( run != null ) {
      for ( Map.Entry<List<Part>, Level> e : run.entrySet() ) {
        if ( e.getValue().live instanceof JobEntryJob entry && entry.getJob() == job ) {
          return new Place( parent.runId(), e.getKey() );
        }
      }
    }
    return null;
  }

  @Override
  public void beforeExecution( Job job, JobEntryCopy copy, JobEntryInterface entry ) {
    quietly( () -> started( job, new Part( copy.getName(), copy.getNr() ), entry ) );
  }

  @Override
  public void afterExecution( Job job, JobEntryCopy copy, JobEntryInterface entry, Result result ) {
    quietly( () -> ended( job, new Part( copy.getName(), copy.getNr() ), entry, result ) );
  }

  private synchronized void started( Job job, Part part, JobEntryInterface entry ) {
    Place parent = places.get( job );
    Level in = parent == null ? null : level( parent );
    if ( in == null ) {
      return;
    }
    in.afterLastStart.clear();
    Map<String, Object> before = in.entries.remove( part ); // and back at the end: the order they last ran in
    if ( in.entries.size() >= RunPicture.MAX_NODES ) {
      return;
    }
    int number = before == null ? 1 : (int) before.get( "execution" ) + 1;
    // A caller sends the name back to open it, and a name that had to be cut would lead nowhere.
    boolean sub = ( entry instanceof JobEntryTrans || entry instanceof JobEntryJob )
      && part.name() != null && part.name().length() <= RunPicture.MAX_NAME;
    Map<String, Object> row = new LinkedHashMap<>();
    row.put( "name", RunPicture.clip( part.name(), RunPicture.MAX_NAME ) );
    row.put( "copy", part.copy() );
    row.put( "execution", number );
    row.put( "state", "running" );
    row.put( "started", Instant.now().toString() );
    row.put( "opens", sub );
    in.entries.put( part, row );
    if ( sub ) {
      Place place = below( parent, part );
      forget( place );
      forgetBelow( place );
      Level level = new Level( entry instanceof JobEntryTrans ? "trans" : "job" );
      level.live = entry;
      level.number = number;
      runs.get( place.runId() ).put( place.path(), level );
    }
  }

  private synchronized void ended( Job job, Part part, JobEntryInterface entry, Result result ) {
    Place parent = places.get( job );
    Level in = parent == null ? null : level( parent );
    Map<String, Object> old = in == null ? null : in.entries.get( part );
    if ( old == null ) {
      return;
    }
    Instant now = Instant.now();
    Map<String, Object> row = new LinkedHashMap<>( old ); // an answer may still hold the old one
    row.put( "state", result.getNrErrors() > 0 ? "failed" : result.isStopped() || stopped( entry ) ? "stopped" : "finished" );
    row.put( "result", result.getResult() );
    row.put( "errors", result.getNrErrors() );
    in.afterLastStart.add( part );
    end( parent, in, part, row, now );
  }

  /** The result of an entry whose transformation or job was stopped doesn't say so. */
  private static boolean stopped( JobEntryInterface entry ) {
    if ( entry instanceof JobEntryTrans t ) {
      return t.getTrans() != null && t.getTrans().isStopped();
    }
    return entry instanceof JobEntryJob j && j.getJob() != null && j.getJob().isStopped();
  }

  /** Completes an entry's row and keeps its sub-run, if it had one. */
  private void end( Place parent, Level in, Part part, Map<String, Object> row, Instant now ) {
    row.put( "ended", now.toString() );
    row.put( "ms", Math.max( 0, now.toEpochMilli() - Instant.parse( (String) row.get( "started" ) ).toEpochMilli() ) );
    Place place = below( parent, part );
    Level level = level( place );
    if ( level != null && level.live != null && !keep( place, level, (String) row.get( "state" ), now ) ) {
      row.put( "opens", false ); // it ran elsewhere, or not at all: there is nothing to show
    }
    in.entries.put( part, row );
  }

  /**
   * Swaps the running sub-run for its plain figures; false when it never ran here.
   *
   * @param entryState how its entry ended, which counts when the sub-run itself never got to an end
   */
  private boolean keep( Place place, Level level, String entryState, Instant now ) {
    if ( level.live instanceof JobEntryTrans entry ) {
      Trans trans = entry.getTrans();
      if ( trans != null && trans.getTransMeta() != null ) {
        level.layout = RunPicture.layout( trans.getTransMeta() );
        level.steps = RunPicture.steps( trans );
        level.state = RunPicture.state( trans );
      }
    }
    level.live = null;
    if ( level.layout == null ) {
      forget( place );
      return false;
    }
    if ( !ENDED.contains( level.state ) ) {
      level.state = entryState;
    }
    level.ended = now;
    level.weight = weightOf( level.layout );
    weight += level.weight;
    kept.add( place );
    for ( Iterator<Place> oldest = kept.iterator(); weight > maxKept && oldest.hasNext(); ) {
      Place gone = oldest.next();
      if ( !gone.equals( place ) ) {
        oldest.remove();
        weight -= runs.get( gone.runId() ).remove( gone.path() ).weight;
      }
    }
    return true;
  }

  /** One for the place itself, one for each step or entry with its figures, less for hops, and notes by their text. */
  private static int weightOf( Map<String, Object> layout ) {
    int weight = 1 + ( (List<?>) layout.get( "nodes" ) ).size() + ( (List<?>) layout.get( "hops" ) ).size() / 2;
    for ( Object note : (List<?>) layout.get( "notes" ) ) {
      weight += 1 + String.valueOf( ( (Map<?, ?>) note ).get( "text" ) ).length() / 250;
    }
    return weight;
  }

  private synchronized void finished( Job job ) {
    Place place = places.remove( job );
    Level level = place == null ? null : level( place );
    if ( level == null ) {
      return;
    }
    Instant now = Instant.now();
    Result result = job.getResult();
    level.ended = now;
    level.state = job.isStopped() ? "stopped"
      : job.getErrors() > 0 || result != null && result.getNrErrors() > 0 ? "failed" : "finished";
    // An entry that ended with an exception never told us.
    for ( Part part : new ArrayList<>( level.entries.keySet() ) ) {
      Map<String, Object> row = level.entries.get( part );
      if ( "running".equals( row.get( "state" ) ) ) {
        row = new LinkedHashMap<>( row );
        row.put( "state", job.isStopped() ? "stopped" : "failed" );
        end( place, level, part, row, now );
      }
    }
    if ( job.isStopped() ) {
      // Kettle doesn't say which entry a stop cut short. Before it starts one it checks that the job wasn't stopped, so
      // what ended before the last start went through. What ended after it ended when the job was stopped; no more is known.
      // The same rule: PdiJobEntriesResource in pentaho-platform. stopped-job.json in both tests is the same example. The
      // words are in the Helix Console's and the Tray page's i18n, the contract in Tray's api/openapi.yaml.
      for ( Part part : level.afterLastStart ) {
        Map<String, Object> row = level.entries.get( part );
        if ( row != null && !"failed".equals( row.get( "state" ) ) ) {
          row = new LinkedHashMap<>( row ); // an answer may still hold the old one
          row.put( "state", "stopped" );
          row.remove( "result" );
          level.entries.put( part, row );
        }
      }
    }
  }

  /** Forgets the runs Carte no longer holds. A running job stays: it may have started after the ids were collected. */
  synchronized void retain( Set<String> runIds ) {
    for ( String runId : new ArrayList<>( runs.keySet() ) ) {
      if ( !runIds.contains( runId ) && places.values().stream().noneMatch( p -> p.runId().equals( runId ) ) ) {
        runs.remove( runId ).values().forEach( level -> weight -= level.weight );
        kept.removeIf( place -> place.runId().equals( runId ) );
      }
    }
  }

  /**
   * What is known of a place in a job's run, or null: {@code kind, state, execution, layout} and {@code steps} or
   * {@code entries}. The layout is null while a sub-run is still being loaded.
   */
  synchronized Map<String, Object> read( String runId, List<Part> path ) {
    Level level = level( new Place( runId, path ) );
    if ( level == null ) {
      return null;
    }
    Trans trans = level.live instanceof JobEntryTrans entry ? entry.getTrans() : null;
    boolean live = trans != null && trans.getTransMeta() != null;
    Map<String, Object> execution = new LinkedHashMap<>();
    execution.put( "number", level.number );
    execution.put( "started", level.started.toString() );
    execution.put( "ended", level.ended == null ? null : level.ended.toString() );
    Map<String, Object> out = new LinkedHashMap<>();
    out.put( "kind", level.kind );
    out.put( "state", live ? RunPicture.state( trans ) : level.state );
    if ( !path.isEmpty() ) {
      out.put( "execution", execution );
    }
    out.put( "layout", live ? RunPicture.layout( trans.getTransMeta() ) : level.layout );
    if ( "trans".equals( level.kind ) ) {
      out.put( "steps", live ? RunPicture.steps( trans ) : level.steps );
    } else {
      out.put( "entries", new ArrayList<>( level.entries.values() ) );
    }
    return out;
  }

  /** How many places are known, in all runs. */
  synchronized int size() {
    return runs.values().stream().mapToInt( Map::size ).sum();
  }

  private Level level( Place place ) {
    Map<List<Part>, Level> run = runs.get( place.runId() );
    return run == null ? null : run.get( place.path() );
  }

  private static Place below( Place parent, Part part ) {
    List<Part> path = new ArrayList<>( parent.path() );
    path.add( part );
    return new Place( parent.runId(), List.copyOf( path ) );
  }

  private void forget( Place place ) {
    Level level = runs.get( place.runId() ).remove( place.path() );
    if ( kept.remove( place ) ) {
      weight -= level.weight;
    }
  }

  /** What an earlier execution of this entry ran. */
  private void forgetBelow( Place place ) {
    int depth = place.path().size();
    for ( List<Part> path : new ArrayList<>( runs.get( place.runId() ).keySet() ) ) {
      if ( path.size() > depth && path.subList( 0, depth ).equals( place.path() ) ) {
        forget( new Place( place.runId(), path ) );
      }
    }
  }

  /**
   * Kettle fails the job when a listener throws, and a picture for Tray is never worth that. Said once per Carte, or it
   * would repeat for every entry.
   */
  static void quietly( Runnable r ) {
    try {
      r.run();
    } catch ( RuntimeException | LinkageError e ) {
      if ( SAID.compareAndSet( false, true ) ) {
        new LogChannel( "Tray" ).logError( "Couldn't follow a job's entries for Tray. The job itself isn't affected", e );
      }
    }
  }
}
