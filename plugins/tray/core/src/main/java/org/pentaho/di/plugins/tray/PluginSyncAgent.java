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

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * Keeps this worker's plugins in step with the wanted set Tray holds for its labels (CWDI-366).
 *
 * <p>When a heartbeat ack names plugins this worker should have ({@code plugins}), and it isn't already working on
 * that wanted set, it:
 * <ol>
 *   <li>downloads each package it needs from Tray, with its own secret, and checks its size and SHA-256;</li>
 *   <li>stages each change with the {@code pdi-plugins} command line (install, upgrade, remove), so each package gets
 *   the checks of any install, against this worker's own trusted keys. If one is refused, what was staged is
 *   cancelled and Tray is told why ({@code failed}); the worker goes on as before;</li>
 *   <li>takes no new runs, drains itself in Tray, and waits for its running work to end. There is no time limit: no
 *   run is cut off. Each heartbeat says how many it waits for;</li>
 *   <li>tells Tray how the last runs ended, says {@code restarting}, stops its heartbeat without deregistering, and
 *   exits with {@link #RESTART_EXIT_CODE}. The worker package's service (systemd {@code Restart=always}, WinSW
 *   {@code onfailure restart}) or the bundled launcher starts it again, and Kettle applies the staged changes before it
 *   loads its plugins (CWDI-361). Registering with the new plugins puts it in step.</li>
 * </ol>
 * Its state goes into every heartbeat as {@code pluginSync}. The out-of-memory marker (CWDI-451) is untouched: it is
 * written only by {@code -XX:OnOutOfMemoryError}, never for this exit.
 */
final class PluginSyncAgent {

  /** Advertised at registration when this PDI has the pdi-plugins command line. */
  static final String CAPABILITY = "plugin-sync";
  /**
   * The exit code that asks for a restart to apply the staged plugins: EX_TEMPFAIL, "try again". Not 0 or 1, not the
   * JVM's 3 for running out of memory, not 143 for SIGTERM; WinSW restarts on any code but 0, systemd on any.
   */
  static final int RESTART_EXIT_CODE = 75;
  static final Pattern ID = Pattern.compile( "[a-z][a-z0-9-]{1,63}" );
  static final Pattern VERSION = Pattern.compile( "\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?" );
  static final Pattern SHA256 = Pattern.compile( "[0-9a-f]{64}" );
  /** No package is bigger than this, whatever Tray says. */
  static final long MAX_PACKAGE_BYTES = 1024L * 1024 * 1024;
  private static final long POLL_MS = 1000;
  private static final long SETTLE_MS = 1000;

  /** What the agent needs from this worker; the real one is in TrayRegistrationService, tests give their own. */
  interface Host {
    /** The Plugin Manager plugins this worker loaded at start, id to version. */
    Map<String, String> installed();

    /** Downloads the package with this SHA-256 from Tray to {@code target}, at most {@code maxBytes}. */
    void download( String sha256, Path target, long maxBytes ) throws Exception;

    int activeRuns();

    /** No new runs start, until {@link #releaseRuns()}. */
    void holdRuns();

    void releaseRuns();

    /** Asks Tray for no new jobs for this worker; true when Tray said yes. */
    boolean drain();

    /** Tells Tray how the last runs ended; true when it confirmed. */
    boolean reportRuns();

    /** Sends a heartbeat now (with the current report); true when Tray answered. */
    boolean beatNow();

    /** Stops the heartbeat without deregistering: this process is about to end. */
    void stopQuietly();

    void exit( int code );

    void sleep( long ms ) throws InterruptedException;
  }

  /** The pdi-plugins command line, as the agent uses it. */
  interface Cli {
    PdiPluginsCli.Result run( List<String> args ) throws Exception;
  }

  /** One package the wanted set asks for. */
  record Wanted( String id, String version, String sha256, long size ) { }

  /** The plugins Tray says this worker should have. */
  record Directive( String wantedId, List<Wanted> wanted, boolean removeOthers ) {

    /** From a heartbeat ack's {@code plugins}; null when there is none or it isn't one this worker can trust. */
    static Directive of( JsonNode n ) {
      if ( n == null || !n.isObject() || !n.path( "wantedId" ).isTextual() ) {
        return null;
      }
      String wantedId = n.get( "wantedId" ).asText();
      if ( !wantedId.matches( "[0-9A-Za-z_-]{1,64}" ) ) {
        return null;
      }
      List<Wanted> wanted = new ArrayList<>();
      for ( JsonNode w : n.path( "wanted" ) ) {
        String id = w.path( "id" ).asText( "" );
        String version = w.path( "version" ).asText( "" );
        String sha = w.path( "sha256" ).asText( "" );
        long size = w.path( "size" ).asLong( -1 );
        if ( !ID.matcher( id ).matches() || !VERSION.matcher( version ).matches() || !SHA256.matcher( sha ).matches()
          || size <= 0 || size > MAX_PACKAGE_BYTES ) {
          return null;
        }
        wanted.add( new Wanted( id, version, sha, size ) );
      }
      return new Directive( wantedId, List.copyOf( wanted ), n.path( "removeOthers" ).asBoolean( false ) );
    }
  }

  private final Host host;
  private final Cli cli;
  private final Path work;
  private final ExecutorService executor;
  private final LogChannelInterface log;

  private volatile String wantedId;
  private volatile String state;
  private volatile String message;
  private volatile Integer waitingRuns;
  private volatile boolean busy;

  PluginSyncAgent( Host host, Cli cli, Path work, ExecutorService executor, LogChannelInterface log ) {
    this.host = host;
    this.cli = cli;
    this.work = work;
    this.executor = executor;
    this.log = log;
  }

  /** What goes in the heartbeat as {@code pluginSync}; null while there is nothing to say. */
  Map<String, Object> report() {
    String s = state;
    String w = wantedId;
    if ( s == null || w == null ) {
      return null;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "wantedId", w );
    m.put( "state", s );
    if ( message != null ) {
      m.put( "message", message.length() > 500 ? message.substring( 0, 500 ) : message );
    }
    if ( waitingRuns != null ) {
      m.put( "waitingRuns", waitingRuns );
    }
    return m;
  }

  /** The heartbeat ack's plugins; starts working on a wanted set it hasn't seen. Called on the heartbeat thread. */
  void onAck( JsonNode plugins ) {
    Directive d = Directive.of( plugins );
    if ( plugins != null && !plugins.isNull() && d == null ) {
      log.logError( "Tray sent plugins this worker can't use (a bad id, version, SHA-256 or size); ignored" );
      return;
    }
    if ( d == null || busy || d.wantedId().equals( wantedId ) ) {
      return;
    }
    busy = true;
    wantedId = d.wantedId();
    state = "staging";
    message = null;
    waitingRuns = null;
    executor.submit( () -> {
      try {
        update( d );
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
      } catch ( RuntimeException e ) {
        fail( "unexpected: " + e );
      } finally {
        busy = false;
      }
    } );
  }

  private void update( Directive d ) throws InterruptedException {
    log.logBasic( "Tray asks for other plugins (wanted set " + d.wantedId() + "): staging them" );
    Map<String, String> have = host.installed();
    List<List<String>> steps = new ArrayList<>();
    List<String> staged = new ArrayList<>();
    Path dir = null;
    try {
      Files.createDirectories( work );
      dir = Files.createTempDirectory( work, "plugin-sync-" );
      for ( Wanted w : d.wanted() ) {
        String current = have.get( w.id() );
        if ( w.version().equals( current ) ) {
          continue;
        }
        if ( current != null && compare( w.version(), current ) < 0 ) {
          fail( w.id() + ": Tray wants " + w.version() + ", older than the installed " + current
            + "; going back is a roll back on the worker (pdi-plugins rollback), which Tray doesn't do" );
          return;
        }
        Path file = dir.resolve( w.id() + "-" + w.version() + ".hpk" );
        host.download( w.sha256(), file, Math.min( MAX_PACKAGE_BYTES, w.size() ) );
        if ( Files.size( file ) != w.size() || !w.sha256().equals( sha256( file ) ) ) {
          fail( w.id() + " " + w.version() + ": the download isn't the package Tray named (size or SHA-256)" );
          return;
        }
        steps.add( List.of( current == null ? "install" : "upgrade", file.toString(), "--yes" ) );
      }
      if ( d.removeOthers() ) {
        for ( String id : have.keySet() ) {
          if ( d.wanted().stream().noneMatch( w -> w.id().equals( id ) ) ) {
            steps.add( List.of( "remove", id, "--yes" ) );
          }
        }
      }
      for ( List<String> step : steps ) {
        PdiPluginsCli.Result r = cli.run( step );
        if ( r.exitCode != 3 && r.exitCode != 0 ) {
          cancel( staged );
          fail( step.get( 0 ) + " " + name( step ) + " was refused: " + r.message() );
          return;
        }
        staged.add( r.json.path( "id" ).asText( idOf( step ) ) );
      }
    } catch ( InterruptedException e ) {
      cancel( staged );
      throw e;
    } catch ( Exception e ) {
      cancel( staged );
      fail( "couldn't get or stage the packages: " + e.getMessage() );
      return;
    } finally {
      delete( dir );
    }
    if ( steps.isEmpty() ) {
      // nothing to change here, though Tray thinks so: registering again tells it what this worker has
      log.logBasic( "Tray's wanted plugins are what this worker has; nothing to stage" );
    }
    log.logBasic( "Staged " + steps.size() + " plugin change(s). This worker takes no new runs, drains itself in Tray "
      + "and restarts when its running work is done" );
    waitForRunsAndRestart();
  }

  private void waitForRunsAndRestart() throws InterruptedException {
    state = "waiting_for_runs";
    host.holdRuns();
    boolean drained = host.drain();
    long idleSince = -1;
    while ( true ) {
      int active = host.activeRuns();
      waitingRuns = active;
      if ( !drained ) {
        drained = host.drain();
      }
      if ( active > 0 ) {
        idleSince = -1;
      } else if ( idleSince < 0 ) {
        idleSince = System.nanoTime();
      } else if ( ( System.nanoTime() - idleSince ) / 1_000_000 >= SETTLE_MS ) {
        break;
      }
      host.sleep( POLL_MS );
    }
    waitingRuns = 0;
    if ( !host.reportRuns() ) {
      log.logBasic( "Tray didn't confirm how the last runs ended; restarting anyway, as no run is going" );
    }
    state = "restarting";
    waitingRuns = null;
    host.beatNow();
    log.logBasic( "Restarting to apply the staged plugins (exit code " + RESTART_EXIT_CODE + ")" );
    host.stopQuietly();
    host.exit( RESTART_EXIT_CODE );
  }

  private void fail( String why ) {
    state = "failed";
    message = why;
    waitingRuns = null;
    log.logError( "Couldn't bring this worker's plugins in step with Tray: " + why );
  }

  /** Drops what this update staged, so a refused package leaves the worker as it was. */
  private void cancel( List<String> staged ) {
    for ( String id : staged ) {
      try {
        PdiPluginsCli.Result r = cli.run( List.of( "cancel", id ) );
        if ( r.exitCode != 0 ) {
          log.logError( "Couldn't cancel the staged change of " + id + ": " + r.message() );
        }
      } catch ( Exception e ) {
        log.logError( "Couldn't cancel the staged change of " + id + ": " + e.getMessage() );
      }
    }
  }

  private static String idOf( List<String> step ) {
    String a = step.get( 1 );
    if ( !a.endsWith( ".hpk" ) ) {
      return a;
    }
    String f = Path.of( a ).getFileName().toString();
    var m = Pattern.compile( "([a-z][a-z0-9-]{1,63}?)-\\d+\\.\\d+\\.\\d+.*\\.hpk" ).matcher( f );
    return m.matches() ? m.group( 1 ) : f;
  }

  private static String name( List<String> step ) {
    String a = step.get( 1 );
    return a.endsWith( ".hpk" ) ? Path.of( a ).getFileName().toString() : a;
  }

  /** Semantic version order; a pre-release comes before its release. */
  static int compare( String a, String b ) {
    String[] pa = a.split( "[-+]", 2 );
    String[] pb = b.split( "[-+]", 2 );
    String[] na = pa[ 0 ].split( "\\." );
    String[] nb = pb[ 0 ].split( "\\." );
    for ( int i = 0; i < 3; i++ ) {
      int c = Long.compare( Long.parseLong( na[ i ] ), Long.parseLong( nb[ i ] ) );
      if ( c != 0 ) {
        return c;
      }
    }
    boolean preA = a.contains( "-" ) && ( !a.contains( "+" ) || a.indexOf( '-' ) < a.indexOf( '+' ) );
    boolean preB = b.contains( "-" ) && ( !b.contains( "+" ) || b.indexOf( '-' ) < b.indexOf( '+' ) );
    if ( preA != preB ) {
      return preA ? -1 : 1;
    }
    return preA ? a.compareTo( b ) : 0;
  }

  static String sha256( Path file ) throws Exception {
    java.security.MessageDigest d = java.security.MessageDigest.getInstance( "SHA-256" );
    try ( var in = Files.newInputStream( file ) ) {
      byte[] buf = new byte[ 65536 ];
      for ( int n; ( n = in.read( buf ) ) > 0; ) {
        d.update( buf, 0, n );
      }
    }
    return java.util.HexFormat.of().formatHex( d.digest() );
  }

  private static void delete( Path dir ) {
    if ( dir == null ) {
      return;
    }
    try ( Stream<Path> s = Files.walk( dir ) ) {
      s.sorted( java.util.Comparator.reverseOrder() ).forEach( p -> p.toFile().delete() );
    } catch ( Exception ignored ) {
      // best effort
    }
  }
}
