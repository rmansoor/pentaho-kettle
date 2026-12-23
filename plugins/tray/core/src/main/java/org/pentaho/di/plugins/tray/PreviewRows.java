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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The rows a preview of the Pentaho Server kept for Tray (CWDI-329), by Tray job id. A preview's run collects its
 * step's rows itself, masked and up to the preview's count; Tray reads them once through {@link TrayRowsServlet}, and
 * that read frees them. Rows nobody read are freed {@link #KEEP_AFTER_END_SECONDS} after the run ends, since a short
 * preview often ends before Tray asks.
 */
final class PreviewRows {

  /** As many as the Pentaho Server lets a preview ask for. */
  static final int MAX_ROWS = 1000;
  /** The most JSON a preview keeps, as Tray sends by default (tray.rows.max-bytes): one row can be large. */
  static final long MAX_BYTES = 64L * 1024 * 1024;
  static final long KEEP_AFTER_END_SECONDS = 60;
  private static final Map<String, Kept> BY_JOB = new ConcurrentHashMap<>();
  private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor( r -> {
    Thread t = new Thread( r, "TrayPreviewRows" );
    t.setDaemon( true );
    return t;
  } );

  private PreviewRows() {
  }

  /** One preview's rows: filled by its run, read once. */
  static final class Kept {
    final List<Map<String, Object>> fields;
    private final int cap;
    private final long maxBytes;
    private final List<String> rows = new ArrayList<>();
    private long bytes;
    private final CountDownLatch done = new CountDownLatch( 1 );
    private boolean capped;
    private volatile String error;

    Kept( List<Map<String, Object>> fields, int cap ) {
      this( fields, cap, MAX_BYTES );
    }

    Kept( List<Map<String, Object>> fields, int cap, long maxBytes ) {
      this.fields = List.copyOf( fields );
      this.cap = Math.max( 1, Math.min( cap, MAX_ROWS ) );
      this.maxBytes = maxBytes;
    }

    /** It has as many rows (or bytes) as it keeps, and one more came, so there were more. */
    synchronized boolean full() {
      return capped;
    }

    /**
     * From the step's threads; returns false once the preview has as many rows, or as many bytes, as it keeps. Then
     * it is {@link #full()}, and the run is stopped: the rest isn't wanted.
     */
    synchronized boolean add( String json ) {
      if ( capped ) {
        return false;
      }
      if ( rows.size() >= cap || bytes + json.length() + 1 > maxBytes ) {
        capped = true;
        return false;
      }
      rows.add( json );
      bytes += json.length() + 1;
      return true;
    }

    /** The run ended; {@code error} is null when it went well. */
    void end( String error ) {
      this.error = error;
      done.countDown();
    }

    /** Waits until the run ended, at most {@code millis}; true if it did. */
    boolean awaitEnd( long millis ) throws InterruptedException {
      return done.await( Math.max( 0, millis ), TimeUnit.MILLISECONDS );
    }

    synchronized List<String> rows() {
      return List.copyOf( rows );
    }

    synchronized boolean capped() {
      return capped;
    }

    String error() {
      return error;
    }
  }

  /** A preview's run is about to start: its rows are kept under its Tray job id from now on. */
  static void collect( String trayJobId, Kept k ) {
    BY_JOB.put( trayJobId, k );
  }

  /** The run ended: its rows wait a while for Tray, then go. */
  static void ended( String trayJobId, Kept k, String error ) {
    k.end( error );
    TIMER.schedule( () -> BY_JOB.remove( trayJobId, k ), KEEP_AFTER_END_SECONDS, TimeUnit.SECONDS );
  }

  /** The preview's rows, still kept; null when there are none for this job. */
  static Kept find( String trayJobId ) {
    return trayJobId == null ? null : BY_JOB.get( trayJobId );
  }

  /** Hands the rows over once: true for the one reader that gets them, which frees them. */
  static boolean take( String trayJobId, Kept k ) {
    return BY_JOB.remove( trayJobId, k );
  }

  /** For tests. */
  static void clear() {
    BY_JOB.clear();
  }
}
