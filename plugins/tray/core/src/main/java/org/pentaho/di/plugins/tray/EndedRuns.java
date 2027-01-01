/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.logging.LoggingBuffer;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.MetricsRegistry;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.JobMap;
import org.pentaho.di.www.TransformationMap;

/**
 * Lets go of the runs this worker has finished (CWDI-645). Kettle keeps an ended run in Carte's lists, with its steps,
 * results and registry entries, and keeps its lines in the log buffer every run shares, until Carte's purge an hour
 * after the run began. Busy neighbours push its lines out of the buffer before that, so Tray's copy of the log lost
 * lines; and all of it is heap the next runs can't use.
 * <p>
 * Some seconds after a run has ended, its log (its own lines and those of its steps and sub-runs) is copied to a file
 * of this worker's, and its lines and registry entries leave Kettle's buffer. The run log page and Tray's kept logs then
 * read the file. After the grace time ({@value #GRACE_SETTING}, 60 minutes unless set, counted from the run's end) the
 * run also leaves Carte's lists. Files go after {@value #HOURS_SETTING} hours (24 unless set: as long as Tray tries to
 * fetch a log), the oldest first when they take more than {@value #MB_SETTING} MB (1024 unless set), and all of them
 * when the worker starts. {@code TRAY_RUN_LOG_FILE_HOURS=0} turns all of this off.
 * <p>
 * A run that is started again under the same Carte id is a new run: its old file goes. Reading and releasing take turns,
 * so a page is never read from a buffer half emptied.
 */
final class EndedRuns {

  static final String GRACE_SETTING = "TRAY_ENDED_RUN_GRACE_MINUTES";
  static final String HOURS_SETTING = "TRAY_RUN_LOG_FILE_HOURS";
  static final String MB_SETTING = "TRAY_RUN_LOG_FILES_MAX_MB";
  static final int DEFAULT_GRACE_MINUTES = 60;
  static final int DEFAULT_HOURS = 24;
  static final int DEFAULT_MB = 1024;
  /** The folder below the Kettle home; one folder in it per worker, as several Cartes can share a Kettle home. */
  static final String FOLDER = "tray-run-logs";
  /** How long after its end a run is left alone: its finish listeners (a log table, Tray's end) read the buffer. */
  static final long SETTLE_MS = 2_000;
  static final long PERIOD_MS = 5_000;
  /** The most runs whose logs are written in one pass over the buffer (each has two files open meanwhile). */
  static final int BATCH = 200;

  /** One run Carte holds that has ended. */
  record Ended( String kind, String carteId, String channelId, List<String> channels, Date since, Instant endedAt,
                Runnable beforeRelease, Runnable remove ) {
  }

  /**
   * The channels of each run, noted when it ended. Kettle's registry purge drops the oldest entries when it holds more
   * than it should; on a busy worker that can be an ended run's before its log is moved, and then its lines could no
   * longer be told apart.
   */
  private static final Map<Object, List<String>> CHANNELS =
    java.util.Collections.synchronizedMap( new java.util.WeakHashMap<>() );

  /**
   * A run Carte holds has ended: its channels are noted, and its log is moved soon after the settle time, not at the
   * next regular look. On a worker ending dozens of short runs a second the shared buffer holds only seconds of lines.
   */
  static void ended( Object run, String channelId ) {
    if ( channelId != null ) {
      CHANNELS.put( run, List.copyOf( LoggingRegistry.getInstance().getLogChannelChildren( channelId ) ) );
    }
    synchronized ( EndedRuns.class ) {
      if ( loop != null && look != null && SOON.compareAndSet( false, true ) ) {
        loop.schedule( look, SETTLE_MS + 100, TimeUnit.MILLISECONDS );
      }
    }
  }

  /** The channels noted when the run ended, with those the registry knows now. */
  static java.util.Set<String> channels( List<String> noted, String channelId ) {
    java.util.Set<String> all = new java.util.HashSet<>( LoggingRegistry.getInstance().getLogChannelChildren( channelId ) );
    if ( noted != null ) {
      all.addAll( noted );
    }
    return all;
  }

  /** What Carte holds. Separate so this can be tested without Carte. */
  interface Runs {
    /** The runs that have ended and are still in Carte's lists. */
    List<Ended> ended();

    /** The keys ({@link #key}) of the runs Carte holds that are going: started again after they ended, for one. */
    java.util.Set<String> going();
  }

  /** Taken to read a run's lines from the buffer; a release takes it alone. */
  private static final ReadWriteLock TURNS = new ReentrantReadWriteLock();
  private static EndedRuns running;
  private static ScheduledExecutorService loop;
  /** One look at Carte's ended runs, for a run that just ended; null when not running. */
  private static Runnable look;
  /** Whether a look is due soon already. */
  private static final java.util.concurrent.atomic.AtomicBoolean SOON = new java.util.concurrent.atomic.AtomicBoolean();

  private final Path folder;
  private final LoggingBuffer buffer;
  private final LogChannelInterface log;
  private final LongSupplier clock;
  private final long graceMs;
  private final long keepMs;
  private final long maxBytes;
  /** key → the log file of an ended run, the oldest first. */
  private final Map<String, RunLogFile> files = new LinkedHashMap<>();
  /**
   * key → the end of a run still in Carte whose log was moved. Its file may be gone already (too old, too many); its
   * lines are not in the buffer any more either way, so it is never written again.
   */
  private final Map<String, Long> moved = new HashMap<>();
  /** key → when the run was first seen ended, for a run Kettle didn't say it ended. */
  private final Map<String, Long> seenEnded = new HashMap<>();
  /** keys of runs whose log couldn't be written: they are left to Carte's purge, as before. */
  private final Map<String, Boolean> failed = new HashMap<>();
  private long bytes;
  /** The lines of runs that left the buffer before their run ended (CWDI-657). */
  final RunLogSpill spill;

  EndedRuns( Path folder, LoggingBuffer buffer, LogChannelInterface log, LongSupplier clock, long graceMs, long keepMs,
             long maxBytes ) {
    this.folder = folder;
    this.buffer = buffer;
    this.log = log;
    this.clock = clock;
    this.graceMs = graceMs;
    this.keepMs = keepMs;
    this.maxBytes = maxBytes;
    this.spill = new RunLogSpill( folder, maxBytes, clock );
  }

  // ---- the running instance ----

  /** Starts on this Carte, unless switched off; the worker's old files are deleted first. */
  static synchronized void start( LogChannelInterface log, String workerId, Function<String, String> settings,
                                  TransformationMap transformations, JobMap jobs ) {
    stop();
    long hours = number( settings.apply( HOURS_SETTING ), DEFAULT_HOURS, log, HOURS_SETTING );
    if ( hours <= 0 ) {
      log.logBasic( "Ended runs stay in Kettle's log buffer and in Carte until Carte's purge (" + HOURS_SETTING + "=0)" );
      TrayLoggingDefaults.keepChildLog( log );
      return;
    }
    long grace = number( settings.apply( GRACE_SETTING ), DEFAULT_GRACE_MINUTES, log, GRACE_SETTING );
    long mb = number( settings.apply( MB_SETTING ), DEFAULT_MB, log, MB_SETTING );
    Path folder = folder( workerId );
    try {
      ServerRunFiles.ownerOnlyFolder( folder.getParent() );
      ServerRunFiles.delete( folder );
      ServerRunFiles.ownerOnlyFolder( folder );
    } catch ( IOException | RuntimeException e ) {
      log.logError( "Ended runs stay in Kettle's log buffer: the folder for their logs can't be made (" + folder + "): "
        + e.getClass().getSimpleName() );
      TrayLoggingDefaults.keepChildLog( log );
      return;
    }
    running = new EndedRuns( folder, KettleLogStore.getAppender(), log, System::currentTimeMillis,
      Math.max( 0, grace ) * 60_000L, hours * 3_600_000L, Math.max( 1, mb ) << 20 );
    boolean tapped = running.spill.tap( running.buffer );
    if ( tapped ) {
      org.pentaho.di.job.Job.setChildLogKeeper( running.spill::keepChildren );
    } else {
      TrayLoggingDefaults.keepChildLog( log ); // nowhere to keep a child's lines
    }
    Runs carte = carte( transformations, jobs );
    loop = Executors.newSingleThreadScheduledExecutor( r -> {
      Thread t = new Thread( r, "tray-ended-runs" );
      t.setDaemon( true );
      return t;
    } );
    EndedRuns store = running;
    loop.scheduleWithFixedDelay( () -> store.sweep( carte, false ), PERIOD_MS, PERIOD_MS, TimeUnit.MILLISECONDS );
    look = () -> {
      SOON.set( false );
      store.sweep( carte, false );
    };
    log.logBasic( "An ended run's log moves to a file " + SETTLE_MS / 1000 + " s after its end, kept " + hours
      + " h (at most " + mb + " MB); the run leaves Carte " + Math.max( 0, grace ) + " min after its end (CWDI-645)"
      + ( tapped ? "; lines that leave the log buffer before then are kept for it (CWDI-657)" : "" ) );
  }

  static synchronized void stop() {
    look = null;
    if ( running != null ) {
      try {
        org.pentaho.di.job.Job.setChildLogKeeper( null );
      } catch ( NoSuchMethodError olderKettle ) {
        // never set
      }
      running.spill.untap();
    }
    if ( loop != null ) {
      loop.shutdownNow();
      loop = null;
    }
    running = null;
  }

  /** For tests: this instance answers {@link #read}, without a loop. */
  static synchronized void use( EndedRuns store ) {
    stop();
    running = store;
  }

  static synchronized EndedRuns running() {
    return running;
  }

  /**
   * Releases every ended run now, without waiting for the grace time: for a restart of the worker (CWDI-459), and
   * when the heap runs short. Without a running instance (switched off), the runs leave Carte and the buffer without a
   * file, as Carte's purge would do.
   *
   * @return how many runs were released
   */
  static int releaseAllNow( TransformationMap transformations, JobMap jobs ) {
    for ( CarteObjectEntry e : new ArrayList<>( transformations.getTransformationObjects() ) ) {
      if ( transformations.getTransformation( e ) == null ) {
        transformations.removeTransformation( e );
      }
    }
    for ( CarteObjectEntry e : new ArrayList<>( jobs.getJobObjects() ) ) {
      if ( jobs.getJob( e ) == null ) {
        jobs.removeJob( e );
      }
    }
    EndedRuns store = running();
    Runs carte = carte( transformations, jobs );
    if ( store != null ) {
      return store.sweep( carte, true );
    }
    int n = 0;
    for ( Ended e : carte.ended() ) {
      e.remove().run();
      KettleLogStore.discardLines( e.channelId(), false );
      n++;
    }
    return n;
  }

  // ---- reading ----

  /**
   * The page of a run's log: from its file once the run has ended and its log was moved, from the buffer otherwise.
   *
   * @param inCarte the run as Carte holds it, or null when Carte no longer holds it
   * @return null when the log is in neither
   */
  static RunLogReader.Page read( String kind, String carteId, TrayLogServlet.Run inCarte, RunLogReader reader,
                                 int fromLine ) {
    TURNS.readLock().lock();
    try {
      EndedRuns store = running();
      if ( ( inCarte == null || !inCarte.running() ) && store != null ) {
        RunLogFile file = store.file( kind, carteId );
        if ( file != null ) {
          try {
            return file.read( fromLine, RunLogReader.MAX_BYTES );
          } catch ( IOException e ) {
            return null; // deleted meanwhile, or the disk failed
          }
        }
      }
      return inCarte == null ? null : reader.read( inCarte.channelId(), inCarte.since(), fromLine );
    } finally {
      TURNS.readLock().unlock();
    }
  }

  synchronized RunLogFile file( String kind, String carteId ) {
    return files.get( key( kind, carteId ) );
  }

  // ---- the work ----

  /**
   * One look at Carte's ended runs: moves the logs of those ended long enough ago to files, takes them out of Carte
   * after the grace time, and deletes old files.
   *
   * @param now without waiting: every ended run is released at once
   * @return how many runs left Carte
   */
  int sweep( Runs carte, boolean now ) {
    int removed = 0;
    try {
      long at = clock.getAsLong();
      List<Ended> runs = carte.ended();
      List<String> stillThere = new ArrayList<>();
      List<Ended> due = new ArrayList<>();
      Map<String, Long> ends = new HashMap<>();
      for ( Ended e : runs ) {
        String key = key( e.kind(), e.carteId() );
        stillThere.add( key );
        long ended = endedAt( key, e, at );
        ends.put( key, ended );
        if ( ( now || at - ended >= SETTLE_MS ) && !alreadyMoved( key, ended ) && !hasFailed( key ) ) {
          due.add( e );
        }
      }
      for ( int from = 0; from < due.size(); from += BATCH ) {
        moveLogs( due.subList( from, Math.min( due.size(), from + BATCH ) ), ends, at );
      }
      for ( Ended e : runs ) {
        String key = key( e.kind(), e.carteId() );
        long ended = ends.get( key );
        if ( !now && at - ended < SETTLE_MS ) {
          continue;
        }
        if ( !alreadyMoved( key, ended ) ) {
          if ( now ) {
            // the log couldn't be kept: the run goes anyway, as Carte's purge would take it
            e.remove().run();
            KettleLogStore.discardLines( e.channelId(), false );
            spill.drop( e.channelId() );
            forget( key );
            removed++;
          }
          continue;
        }
        if ( now || at - ended >= graceMs ) {
          e.remove().run();
          forget( key );
          removed++;
        }
      }
      tidy( carte.going(), stillThere, at );
    } catch ( RuntimeException | LinkageError e ) {
      log.logError( "Couldn't release ended runs this time: " + e );
    }
    return removed;
  }

  private synchronized long endedAt( String key, Ended e, long at ) {
    if ( e.endedAt() != null ) {
      seenEnded.remove( key );
      return e.endedAt().toEpochMilli();
    }
    return seenEnded.computeIfAbsent( key, k -> at );
  }

  /** Whether the log of this run, ended at {@code ended}, was moved; the file of an earlier end goes. */
  private boolean alreadyMoved( String key, long ended ) {
    RunLogFile old;
    synchronized ( this ) {
      Long movedEnd = moved.get( key );
      if ( movedEnd == null || movedEnd == ended ) {
        return movedEnd != null;
      }
      moved.remove( key );
      old = files.remove( key );
      bytes -= old == null ? 0 : old.bytes();
    }
    if ( old != null ) {
      old.delete(); // the run was started again and ended again
    }
    return false;
  }

  private synchronized boolean hasFailed( String key ) {
    return failed.containsKey( key );
  }

  /**
   * Writes the runs' logs to their files in one pass over the buffer, then takes their lines out of the buffer in one
   * more pass, and their entries out of the registry. A run whose file couldn't be written keeps its lines.
   */
  private void moveLogs( List<Ended> batch, Map<String, Long> ends, long at ) {
    for ( Ended e : batch ) {
      try {
        e.beforeRelease().run();
      } catch ( RuntimeException | LinkageError ignored ) {
        // what is said of the run's errors is read from the buffer once more if needed, and found empty
      }
    }
    List<RunLogFile.Target> targets = new ArrayList<>( batch.size() );
    for ( Ended e : batch ) {
      targets.add( new RunLogFile.Target( name( key( e.kind(), e.carteId() ) ), channels( e.channels(), e.channelId() ),
        e.since(), e.channelId() ) );
    }
    TURNS.writeLock().lock();
    try {
      List<RunLogFile> written = RunLogFile.writeAll( folder, buffer, targets, at, () -> spill.flush( 10_000 ), spill );
      java.util.Set<String> channels = new java.util.HashSet<>();
      List<String> roots = new ArrayList<>();
      int lines = 0;
      for ( int i = 0; i < batch.size(); i++ ) {
        Ended e = batch.get( i );
        String key = key( e.kind(), e.carteId() );
        RunLogFile file = written.get( i );
        synchronized ( this ) {
          if ( file == null ) {
            failed.put( key, Boolean.TRUE );
          } else {
            files.put( key, file );
            moved.put( key, ends.get( key ) );
            bytes += file.bytes();
          }
        }
        RunLogStream.logWritten( key, file == null ? -1 : file.lastLineOfRun() ); // CWDI-651
        if ( file == null ) {
          log.logError( "Couldn't write the log of run " + e.carteId() + " to a file; it stays in Kettle's log buffer" );
          continue;
        }
        lines += file.lines();
        spill.drop( e.channelId() );
        channels.addAll( targets.get( i ).channels() );
        roots.add( e.channelId() );
      }
      try {
        buffer.removeChannelsFromBuffer( channels );
      } catch ( NoSuchMethodError olderKettle ) {
        channels.forEach( buffer::removeChannelFromBuffer ); // a Kettle core before CWDI-645: one pass per channel
      }
      for ( String id : channels ) {
        MetricsRegistry.getInstance().getSnapshotLists().remove( id );
        MetricsRegistry.getInstance().getSnapshotMaps().remove( id );
      }
      for ( String root : roots ) {
        LoggingRegistry.getInstance().removeIncludingChildren( root );
      }
      if ( log.isDetailed() && !roots.isEmpty() ) {
        log.logDetailed( "The logs of " + roots.size() + " ended run(s), " + lines + " lines, moved to files" );
      }
    } finally {
      TURNS.writeLock().unlock();
    }
  }

  private synchronized void forget( String key ) {
    seenEnded.remove( key );
    failed.remove( key );
  }

  /** Deletes the files of runs started again, those past their time, and the oldest while there are too many. */
  private void tidy( java.util.Set<String> going, List<String> stillThere, long at ) {
    List<RunLogFile> drop = new ArrayList<>();
    synchronized ( this ) {
      seenEnded.keySet().retainAll( stillThere );
      failed.keySet().retainAll( stillThere );
      moved.keySet().retainAll( stillThere );
      moved.keySet().removeAll( going );
      for ( Iterator<Map.Entry<String, RunLogFile>> it = files.entrySet().iterator(); it.hasNext(); ) {
        Map.Entry<String, RunLogFile> f = it.next();
        boolean tooFull = bytes > maxBytes; // the oldest come first
        if ( tooFull || at - f.getValue().writtenAt() >= keepMs || going.contains( f.getKey() ) ) {
          drop.add( f.getValue() );
          bytes -= f.getValue().bytes();
          it.remove();
        }
      }
    }
    drop.forEach( RunLogFile::delete );
    spill.expire( at - keepMs );
  }

  synchronized int fileCount() {
    return files.size();
  }

  synchronized long fileBytes() {
    return bytes;
  }

  // ---- Carte ----

  static Runs carte( TransformationMap transformations, JobMap jobs ) {
    return new Runs() {
      @Override
      public List<Ended> ended() {
        List<Ended> out = new ArrayList<>();
        for ( CarteObjectEntry entry : transformations.getTransformationObjects() ) {
          Trans trans = transformations.getTransformation( entry );
          if ( trans != null && trans.isFinishedOrStopped()
            && !trans.isRunning() ) {
            out.add( new Ended( "trans", entry.getId(), trans.getLogChannelId(), CHANNELS.get( trans ),
              since( trans.getLogChannelId() ),
              RunEnds.endOf( trans, instant( trans.getCurrentDate() ) ), () -> RunErrors.of( trans, true ),
              () -> {
                transformations.removeTransformation( entry );
                trans.setRepository( null );
              } ) );
          }
        }
        for ( CarteObjectEntry entry : jobs.getJobObjects() ) {
          Job job = jobs.getJob( entry );
          if ( job != null && ( job.isFinished() || job.isStopped() )
            && !job.isActive() ) {
            out.add( new Ended( "job", entry.getId(), job.getLogChannelId(), CHANNELS.get( job ),
              since( job.getLogChannelId() ),
              RunEnds.endOf( job, instant( job.getCurrentDate() ) ), () -> RunErrors.of( job, true ),
              () -> {
                LoggingRegistry.getInstance().removeLogChannelFileWriterBuffer( job.getLogChannelId() );
                jobs.removeJob( entry );
                job.setRepository( null );
              } ) );
          }
        }
        return out;
      }

      @Override
      public java.util.Set<String> going() {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for ( CarteObjectEntry entry : transformations.getTransformationObjects() ) {
          Trans trans = transformations.getTransformation( entry );
          if ( trans != null && ( trans.isRunning() || trans.isPreparing() || trans.isInitializing() ) ) {
            keys.add( key( "trans", entry.getId() ) );
          }
        }
        for ( CarteObjectEntry entry : jobs.getJobObjects() ) {
          Job job = jobs.getJob( entry );
          if ( job != null && job.isActive() ) {
            keys.add( key( "job", entry.getId() ) );
          }
        }
        return keys;
      }
    };
  }

  private static Date since( String channelId ) {
    LoggingObjectInterface channel = LoggingRegistry.getInstance().getLoggingObject( channelId );
    return channel == null ? null : channel.getRegistrationDate();
  }

  private static Instant instant( Date d ) {
    return d == null ? null : d.toInstant();
  }

  // ---- names and settings ----

  static Path folder( String workerId ) {
    return Paths.get( Const.getKettleDirectory(), FOLDER, ServerRunFiles.fileName( workerId ) );
  }

  static String key( String kind, String carteId ) {
    return kind + "/" + carteId;
  }

  /** A run's file name: its Carte id can hold any character. */
  static String name( String key ) {
    try {
      byte[] hash = MessageDigest.getInstance( "SHA-256" ).digest( key.getBytes( StandardCharsets.UTF_8 ) );
      return HexFormat.of().formatHex( hash, 0, 16 );
    } catch ( NoSuchAlgorithmException e ) {
      throw new IllegalStateException( e );
    }
  }

  /** A whole number setting; the default when unset or not a number (said once in the log). */
  static long number( String value, long otherwise, LogChannelInterface log, String name ) {
    if ( value == null || value.isBlank() ) {
      return otherwise;
    }
    try {
      return Long.parseLong( value.trim() );
    } catch ( NumberFormatException e ) {
      log.logError( name + " must be a whole number, not \"" + value.trim() + "\"; using " + otherwise );
      return otherwise;
    }
  }

  /** A setting from the environment, else from the system properties ({@code kettle.properties} ends up there). */
  static String setting( String name ) {
    String env = System.getenv( name );
    return env != null && !env.isBlank() ? env : System.getProperty( name );
  }
}
