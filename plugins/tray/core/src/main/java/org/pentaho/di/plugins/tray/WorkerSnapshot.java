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

import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.core.logging.LogChannel;

/**
 * Builds the registration and heartbeat payloads of the Tray API from this Carte's runtime: the JVM and OS beans,
 * {@link PdiVersion}, and the transformations and jobs Carte holds.
 * <p>
 * A heartbeat carries every run whose status changed since the last <em>acknowledged</em> heartbeat, at most
 * {@link #MAX_RUNS_PER_BEAT}; the rest go in the next beat. A run is marked reported only when Tray acknowledges the
 * beat that carried it, so a lost beat is resent. Not thread-safe: the registration service calls it from its single
 * heartbeat thread.
 */
public class WorkerSnapshot {

  public static final int MAX_RUNS_PER_BEAT = 500;

  /** One transformation or job, as Carte sees it now. */
  public static final class Run {
    final String carteId;
    final String kind;
    final String name;
    final String status;
    final String error;
    final Instant startedAt;
    final Instant endedAt;
    final String trayJobId;
    /** Tray sent it and it is being started: it holds its slot already (CWDI-341). */
    final boolean starting;
    /** What the run used, measured from its threads; only on an ended run, when known (CWDI-368). */
    RunUsage.Figures usage;
    /** Why it failed, as a code Tray knows: {@code memory_guard} for a run the memory guard stopped (CWDI-444), {@code memory_share} for a run without a limit it stopped for holding more than its share (CWDI-450). */
    String errorCode;

    public Run( String carteId, String kind, String name, String status, String error, Instant startedAt,
                Instant endedAt, String trayJobId ) {
      this( carteId, kind, name, status, error, startedAt, endedAt, trayJobId, false );
    }

    public Run( String carteId, String kind, String name, String status, String error, Instant startedAt,
                Instant endedAt, String trayJobId, boolean starting ) {
      this.starting = starting;
      this.carteId = carteId;
      this.kind = kind;
      this.name = name;
      this.status = status;
      this.error = error;
      this.startedAt = startedAt;
      this.endedAt = endedAt;
      this.trayJobId = trayJobId;
    }

    /**
     * True while the run holds an execution slot. "Preparing executing" and "Initializing" don't count: a healthy run
     * leaves them within milliseconds, and a run that failed while preparing stays in "Preparing executing" for good.
     * A run Tray sent counts while it is being started, so Tray never sees its slot as free in between (CWDI-341).
     */
    boolean isActive() {
      if ( starting ) {
        return true;
      }
      String s = status == null ? "" : status.toLowerCase( Locale.ROOT );
      return s.startsWith( "running" ) || s.startsWith( "paused" ) || s.startsWith( "halting" );
    }

    Map<String, Object> toJson() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put( "carteId", carteId );
      m.put( "kind", kind );
      m.put( "name", name );
      m.put( "status", status );
      putIfSet( m, "error", error );
      putIfSet( m, "errorCode", errorCode );
      putIfSet( m, "startedAt", startedAt == null ? null : startedAt.toString() );
      putIfSet( m, "endedAt", endedAt == null ? null : endedAt.toString() );
      putIfSet( m, "trayJobId", trayJobId );
      if ( usage != null && endedAt != null ) {
        m.put( "usage", usage.toJson() );
      }
      return m;
    }
  }

  /** Where the current runs come from; Carte's transformation and job maps in production. */
  public interface RunSource {
    List<Run> currentRuns();
  }

  /** A heartbeat ready to send, and the run statuses it reports. */
  public static final class Beat {
    final long seq;
    final Map<String, Object> body;
    final Map<String, String> reported;

    Beat( long seq, Map<String, Object> body, Map<String, String> reported ) {
      this.seq = seq;
      this.body = body;
      this.reported = reported;
    }

    public long getSeq() {
      return seq;
    }

    public Map<String, Object> getBody() {
      return body;
    }

    /** carteId → status this beat reports. */
    public Map<String, String> getReported() {
      return reported;
    }
  }

  /** This worker refuses everything that isn't a run of the Pentaho Server. */
  static final String SERVER_RUNS_ONLY = "server-runs-only";

  private final TrayConfig config;
  private final SlaveServer slaveServer;
  private final RunSource runs;

  /** carteId → the status Tray has acknowledged. */
  private final Map<String, String> acknowledged = new HashMap<>();
  private long nextSeq;
  /** CWDI-364: read once, at the first registration; Kettle loads plugins only at start. */
  private Supplier<List<Map<String, Object>>> installedPlugins = () -> InstalledPlugins.report(
    msg -> new LogChannel( TrayRegistrationService.LOG_CHANNEL ).logBasic( "WARNING: " + msg ) );
  private List<Map<String, Object>> plugins;
  private boolean pluginsRead;
  private volatile WorkerRunKeys runKeys;

  public WorkerSnapshot( TrayConfig config, SlaveServer slaveServer, RunSource runs ) {
    this.config = config;
    this.slaveServer = slaveServer;
    this.runs = runs;
  }

  /** For tests: where the installed plugins come from. */
  void setInstalledPlugins( Supplier<List<Map<String, Object>>> installedPlugins ) {
    this.installedPlugins = installedPlugins;
    this.pluginsRead = false;
  }

  WorkerRunKeys runKeys() {
    return runKeys;
  }

  /** The keys to offer Tray for runs of the Pentaho Server; null for none. */
  void setRunKeys( WorkerRunKeys runKeys ) {
    this.runKeys = runKeys;
  }

  private OutOfMemoryMarker oomMarker = OutOfMemoryMarker.here();

  /** For tests: where the out-of-memory marker is. */
  void setOutOfMemoryMarker( OutOfMemoryMarker oomMarker ) {
    this.oomMarker = oomMarker;
  }

  /** Tray took a registration (CWDI-451): the marker it carried counts once. Why it couldn't go, or null. */
  String lastExitReported() {
    return oomMarker.reported();
  }

  /** When the process restarted in place (CWDI-459), and how that went; null before any restart. */
  private static volatile Instant restartedAt;
  private static volatile Map<String, Object> restartNote;

  /** After a soft restart: the worker registers as a process started at {@code at}, with {@code note}. */
  static void restarted( Instant at, Map<String, Object> note ) {
    restartedAt = at;
    restartNote = note;
  }

  /** POST /api/v1/workers. */
  public Map<String, Object> registration() {
    Runtime rt = Runtime.getRuntime();
    RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "workerId", config.getWorkerId() );
    m.put( "name", slaveServer != null && slaveServer.getName() != null ? slaveServer.getName() : config.getWorkerId() );
    m.put( "advertisedUrl", config.getAdvertisedUrl() );
    m.put( "pdiVersion", PdiVersion.get() );
    m.put( "javaVersion", System.getProperty( "java.version" ) );
    m.put( "os", System.getProperty( "os.name" ) + " " + System.getProperty( "os.version" ) + " "
      + System.getProperty( "os.arch" ) );
    m.put( "cpuCores", rt.availableProcessors() );
    m.put( "maxHeapBytes", rt.maxMemory() );
    m.put( "slots", config.getSlots() );
    m.put( "labels", config.getLabels() );
    // CWDI-217: Tray signs its calls to this worker with the worker secret instead of a Carte login.
    // CWDI-209: this worker can push live run events to Tray.
    // CWDI-230: this worker serves its run logs through trayLog, only advertised when it would answer.
    List<String> capabilities = new ArrayList<>( List.of( TraySignature.CAPABILITY, "event-relay",
      TrayControlServlet.CAPABILITY ) );
    if ( TrayRestartServlet.servedHere() ) {
      capabilities.add( TrayRestartServlet.CAPABILITY ); // CWDI-459
    }
    if ( TrayRegistrationService.canSyncPlugins() ) {
      capabilities.add( PluginSyncAgent.CAPABILITY ); // CWDI-366: keeps its plugins in step with Tray
    }
    if ( config.isRunLogServed() ) {
      capabilities.add( TrayLogServlet.CAPABILITY );
      capabilities.add( TrayDetailsServlet.CAPABILITY ); // CWDI-247: steps, entries and layout, under the same rule
      capabilities.add( TrayRowsServlet.CAPABILITY ); // CWDI-332: a step's rows, under the same rule
    }
    WorkerRunKeys keys = runKeys;
    if ( config.isServerRunsOnly() ) {
      capabilities.add( SERVER_RUNS_ONLY );
      if ( keys != null ) {
        m.put( "runKeys", keys.publicKeys() );
      }
    }
    m.put( "capabilities", capabilities );
    // CWDI-364: the installed plugins and versions; left out ("not reported") when they can't be read
    if ( !pluginsRead ) {
      plugins = installedPlugins.get();
      pluginsRead = true;
    }
    if ( plugins != null ) {
      m.put( "plugins", plugins );
    }
    Instant restarted = restartedAt;
    m.put( "startedAt", ( restarted != null ? restarted : Instant.ofEpochMilli( runtime.getStartTime() ) ).toString() );
    Map<String, Object> note = restartNote;
    if ( note != null ) {
      m.put( "restart", note );
    }
    // CWDI-451: the previous process ran out of memory
    Map<String, Object> lastExit = oomMarker.lastExit();
    if ( lastExit != null ) {
      m.put( "lastExit", lastExit );
    }
    return m;
  }

  /** The next heartbeat: metrics plus the runs that changed since the last acknowledged beat. */
  public Beat nextHeartbeat() {
    List<Run> current = runs.currentRuns();
    Set<String> present = new HashSet<>();
    int active = 0;
    List<Map<String, Object>> changed = new ArrayList<>();
    Map<String, String> reported = new LinkedHashMap<>();
    for ( Run r : current ) {
      present.add( r.carteId );
      if ( r.isActive() ) {
        active++;
      }
      if ( changed.size() < MAX_RUNS_PER_BEAT && !r.status.equals( acknowledged.get( r.carteId ) ) ) {
        changed.add( r.toJson() );
        reported.put( r.carteId, r.status );
      }
    }
    // CWDI-332: a transformation running for trayRows holds a slot too, though it isn't one of Carte's runs.
    active += TrayRowsServlet.active();
    // Forget runs Carte has purged; Tray keeps their history.
    acknowledged.keySet().retainAll( present );

    Map<String, Object> body = new LinkedHashMap<>();
    long seq = nextSeq++;
    body.put( "seq", seq );
    body.put( "at", Instant.now().toString() );
    body.put( "metrics", metrics( active ) );
    body.put( "runs", changed );
    return new Beat( seq, body, Collections.unmodifiableMap( reported ) );
  }

  /** Tray accepted the beat: its runs count as reported. */
  public void acknowledge( Beat beat ) {
    acknowledged.putAll( beat.reported );
  }

  /** True when Tray has acknowledged the current status of every run, so nothing is lost by deregistering. */
  public boolean allReported() {
    for ( Run r : runs.currentRuns() ) {
      if ( !r.status.equals( acknowledged.get( r.carteId ) ) ) {
        return false;
      }
    }
    return true;
  }

  /** The runs going on this Carte now, whoever started them. Safe from any thread. */
  public List<Run> activeRuns() {
    List<Run> active = new ArrayList<>();
    for ( Run r : runs.currentRuns() ) {
      if ( r.isActive() ) {
        active.add( r );
      }
    }
    return active;
  }

  /** Tray lost this worker (it answered 404): report every run again after re-registering. */
  public void forgetReported() {
    acknowledged.clear();
  }

  private static Map<String, Object> metrics( int slotsInUse ) {
    Runtime rt = Runtime.getRuntime();
    OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "heapUsedBytes", rt.totalMemory() - rt.freeMemory() );
    m.put( "heapMaxBytes", rt.maxMemory() );
    if ( os instanceof com.sun.management.OperatingSystemMXBean ) {
      long cpuNanos = ( (com.sun.management.OperatingSystemMXBean) os ).getProcessCpuTime();
      if ( cpuNanos >= 0 ) {
        m.put( "cpuProcessMillis", cpuNanos / 1_000_000L );
      }
    }
    m.put( "loadAverage", os.getSystemLoadAverage() );
    m.put( "threadCount", ManagementFactory.getThreadMXBean().getThreadCount() );
    m.put( "uptimeMs", ManagementFactory.getRuntimeMXBean().getUptime() );
    m.put( "slotsInUse", slotsInUse );
    return m;
  }


  private static void putIfSet( Map<String, Object> m, String key, String value ) {
    if ( value != null && !value.isEmpty() ) {
      m.put( key, value );
    }
  }
}
