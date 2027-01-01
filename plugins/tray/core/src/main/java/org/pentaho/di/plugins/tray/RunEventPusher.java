/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.util.HttpClientManager;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Pushes one dispatched run's live events to Tray (CWDI-209): {@code POST /api/v1/runs/{trayJobId}/events}.
 * <p>
 * Events are queued by {@link #enqueue} and sent in batches every {@link #FLUSH_INTERVAL_MS} on this pusher's own
 * thread, so a slow Tray never holds up the run. Each push carries the registration token, like the heartbeat, and
 * the worker's signature in {@code X-Tray-Signature}: the CWDI-217 scheme ({@link TraySignature}), signed by the worker
 * this time, over the method, the path below Tray's base URL, the time, a nonce and the body. Tray checks it against
 * its hash of this worker's secret, so the secret itself is never sent with a push.
 * <p>
 * {@link #finish} queues the run's {@code end} event and sends what is left, then stops the thread; it returns at
 * once. Rows are never sent. A batch Tray can't be reached for is dropped (with a log line): the run's state still
 * reaches Tray in the heartbeat, which also ends the stream.
 */
public class RunEventPusher implements AutoCloseable {

  static final long FLUSH_INTERVAL_MS = 500;
  static final int MAX_BATCH = 200;
  static final int MAX_QUEUE = 10_000;
  /** Log lines for the kept log waiting to go (CWDI-651); when full, the stream stops and Tray fetches the rest. */
  static final int MAX_LINES = 20_000;
  /** The most events Tray takes in one push. */
  static final int MAX_EVENTS = 500;
  /** The most pushes one flush sends while log lines wait: a chatty run's lines go at up to 8,000 a second. */
  static final int MAX_PUSHES_PER_FLUSH = 8;
  /** What one push may carry, in JSON bytes, well under the 1 MiB Tray takes. */
  static final int MAX_PUSH_BYTES = 900 * 1024;
  static final int CONNECT_TIMEOUT_MS = 5_000;
  static final int READ_TIMEOUT_MS = 10_000;

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final SecureRandom RANDOM = new SecureRandom();

  private final String url;
  private final String path;
  private final String token;
  private final String workerId;
  private final String carteId;
  private final Supplier<String> secret;
  private final LongSupplier clock;
  private final LogChannelInterface log;
  private final CloseableHttpClient http;
  private final ScheduledExecutorService executor;
  private final BlockingQueue<Map<String, Object>> queue = new LinkedBlockingQueue<>( MAX_QUEUE );
  private final AtomicBoolean finished = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicBoolean warnedFull = new AtomicBoolean();
  private final BlockingQueue<Map<String, Object>> lines = new LinkedBlockingQueue<>( MAX_LINES );
  /** Runs before each push: gives this pusher the log lines that are due. */
  private volatile Runnable lineSource;
  /** The end, once the run ended: it goes after the last log line. */
  private volatile Map<String, Object> end;

  /** A pusher for one run, already flushing on its own daemon thread. */
  public static RunEventPusher start( String trayBaseUrl, String token, String trayJobId, String workerId,
                                      String carteId, Supplier<String> secret, LogChannelInterface log ) {
    ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor( r -> {
      Thread t = new Thread( r, "TrayEvents-" + trayJobId );
      t.setDaemon( true );
      return t;
    } );
    CloseableHttpClient http = HttpClientManager.getInstance().createBuilder()
      .setConnectionTimeout( CONNECT_TIMEOUT_MS ).setSocketTimeout( READ_TIMEOUT_MS ).build();
    RunEventPusher p = new RunEventPusher( trayBaseUrl, token, trayJobId, workerId, carteId, secret,
      TrayCallGuard.SYSTEM_CLOCK, log, http, executor );
    executor.scheduleWithFixedDelay( p::flushSafely, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS );
    return p;
  }

  RunEventPusher( String trayBaseUrl, String token, String trayJobId, String workerId, String carteId,
                  Supplier<String> secret, LongSupplier clock, LogChannelInterface log, CloseableHttpClient http,
                  ScheduledExecutorService executor ) {
    String base = trayBaseUrl.endsWith( "/" ) ? trayBaseUrl.substring( 0, trayBaseUrl.length() - 1 ) : trayBaseUrl;
    // Signed as the path below Tray's base URL, which is what Tray sees below its own context path.
    this.path = "/api/v1/runs/" + trayJobId + "/events";
    this.url = base + path;
    this.token = token;
    this.workerId = workerId;
    this.carteId = carteId;
    this.secret = secret;
    this.clock = clock;
    this.log = log;
    this.http = http;
    this.executor = executor;
  }

  /**
   * Queues an event: {@code kind} is {@code status}, {@code metrics}, {@code log} or {@code error}; never {@code rows},
   * which is ignored, as is anything after {@link #finish}. Never blocks: when the queue is full the event is dropped.
   */
  public void enqueue( String kind, Map<String, Object> source, Map<String, Object> data ) {
    if ( "rows".equals( kind ) || "end".equals( kind ) || finished.get() ) {
      return;
    }
    offer( kind, source, data );
  }

  /** Queues the run's {@code end} event and sends what is left on this pusher's thread, then stops. Returns at once. */
  public void finish( String state ) {
    finish( state, null );
  }

  /** As {@link #finish(String)}, with more in the end's data: where the streamed log ends (CWDI-651). */
  void finish( String state, Map<String, Object> endData ) {
    if ( !finished.compareAndSet( false, true ) ) {
      return;
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put( "state", state );
    if ( endData != null ) {
      data.putAll( endData );
    }
    end = event( "end", Map.of( "type", "run" ), data );
    try {
      executor.execute( () -> {
        drain();
        close();
      } );
    } catch ( RejectedExecutionException e ) {
      close(); // already closed
    }
  }

  /** Stops the thread and the HTTP client. Safe to call more than once; queued events not yet sent are dropped. */
  @Override
  public void close() {
    if ( !closed.compareAndSet( false, true ) ) {
      return;
    }
    finished.set( true );
    executor.shutdown();
    try {
      http.close();
    } catch ( IOException e ) {
      // closing anyway
    }
  }

  boolean isClosed() {
    return closed.get();
  }

  /**
   * Queues one line of the run's log for Tray's kept log (CWDI-651): {@code nr}, {@code prev} and {@code text}.
   *
   * @return false when the queue is full or the pusher closed: the line isn't sent
   */
  boolean offerLine( Map<String, Object> data ) {
    return !closed.get() && lines.offer( event( "logline", Map.of( "type", "run" ), data ) );
  }

  /** Sets what runs before each push (CWDI-651). */
  void setLineSource( Runnable source ) {
    this.lineSource = source;
  }

  /** Runs {@code task} on this pusher's thread after {@code delayMs}; not at all once it is closed. */
  void later( Runnable task, long delayMs ) {
    try {
      executor.schedule( task, delayMs, TimeUnit.MILLISECONDS );
    } catch ( RejectedExecutionException e ) {
      // closed
    }
  }

  /** Runs {@code task} on this pusher's thread; not at all once it is closed. */
  void onThread( Runnable task ) {
    try {
      executor.execute( task );
    } catch ( RejectedExecutionException e ) {
      // closed
    }
  }

  // ------------------------------------------------------------------ internals

  private void offer( String kind, Map<String, Object> source, Map<String, Object> data ) {
    Map<String, Object> e = event( kind, source, data );
    if ( !queue.offer( e ) && warnedFull.compareAndSet( false, true ) ) {
      // Once per run: this log line must not itself flood the queue.
      log.logBasic( "Tray events: the queue is full, so some of this run's events are not sent" );
    }
  }

  private static Map<String, Object> event( String kind, Map<String, Object> source, Map<String, Object> data ) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put( "kind", kind );
    e.put( "at", System.currentTimeMillis() );
    if ( source != null ) {
      e.put( "source", source );
    }
    if ( data != null ) {
      e.put( "data", data );
    }
    return e;
  }

  private void drain() {
    while ( ( !queue.isEmpty() || !lines.isEmpty() || end != null ) && !closed.get() ) {
      flush();
    }
  }

  private void flushSafely() {
    try {
      flush();
    } catch ( RuntimeException e ) {
      log.logDetailed( "Tray events: " + e );
    }
  }

  /**
   * Sends up to {@link #MAX_BATCH} queued events in one signed push, with as many log lines as fit in
   * {@link #MAX_PUSH_BYTES}; the end goes once no line is left.
   */
  void flush() {
    Runnable source = lineSource;
    if ( source != null && !finished.get() ) {
      try {
        source.run();
      } catch ( RuntimeException | LinkageError e ) {
        // the lines are the run log file's anyway
      }
    }
    for ( int i = 0; i < MAX_PUSHES_PER_FLUSH && pushOnce(); i++ ) {
      if ( lines.isEmpty() ) {
        break;
      }
    }
  }

  /** Sends one push; false when there was nothing to send. */
  private boolean pushOnce() {
    List<Map<String, Object>> batch = new ArrayList<>( MAX_BATCH );
    queue.drainTo( batch, MAX_BATCH );
    if ( !lines.isEmpty() ) {
      long room = MAX_PUSH_BYTES - batch.stream().mapToLong( RunEventPusher::size ).sum();
      for ( Map<String, Object> line = lines.peek(); line != null; line = lines.peek() ) {
        long size = size( line );
        if ( batch.size() >= MAX_EVENTS || size > room && room < MAX_PUSH_BYTES ) {
          break; // the next push takes it; one line alone always fits
        }
        batch.add( lines.poll() );
        room -= size;
      }
    }
    Map<String, Object> last = end;
    if ( last != null && lines.isEmpty() && queue.isEmpty() && batch.size() < MAX_EVENTS ) {
      batch.add( last );
      end = null;
    }
    if ( batch.isEmpty() ) {
      return false;
    }
    String key = secret.get();
    if ( key == null ) {
      log.logDetailed( "Tray events: this worker has no Tray secret now; " + batch.size() + " events not sent" );
      return true;
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put( "workerId", workerId );
    body.put( "carteId", carteId );
    body.put( "events", batch );
    try {
      byte[] bytes = JSON.writeValueAsBytes( body );
      HttpPost post = new HttpPost( url );
      post.setHeader( "Authorization", "Bearer " + token );
      post.setHeader( TraySignature.HEADER,
        TraySignature.sign( TraySignature.key( key ), "POST", path, clock.getAsLong(), nonce(), bytes ) );
      post.setEntity( new ByteArrayEntity( bytes, ContentType.APPLICATION_JSON ) );
      try ( CloseableHttpResponse response = http.execute( post ) ) {
        int status = response.getStatusLine().getStatusCode();
        String text = response.getEntity() == null ? "" : EntityUtils.toString( response.getEntity(), StandardCharsets.UTF_8 );
        if ( status < 200 || status >= 300 ) {
          log.logBasic( "Tray events: Tray refused " + batch.size() + " events (HTTP " + status + "): " + abbreviate( text ) );
        }
      }
    } catch ( IOException e ) {
      log.logDetailed( "Tray events: couldn't reach Tray at " + url + "; " + batch.size() + " events not sent: " + e );
      return false; // not again in this flush
    }
    return true;
  }

  /** About the event's size in JSON: its text counted as if every character needed escaping only when one does. */
  private static long size( Map<String, Object> event ) {
    Object data = event.get( "data" );
    if ( !( data instanceof Map<?, ?> d ) ) {
      return 200;
    }
    long size = 200;
    for ( Object v : d.values() ) {
      if ( v instanceof String text ) {
        size += jsonLength( text );
      } else {
        size += 24;
      }
    }
    return size;
  }

  private static long jsonLength( String text ) {
    long n = 2;
    for ( int i = 0; i < text.length(); i++ ) {
      char c = text.charAt( i );
      n += c < 0x20 ? 6 : c == '"' || c == '\\' ? 2 : c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
    }
    return n;
  }

  private static String nonce() {
    byte[] n = new byte[ 18 ];
    RANDOM.nextBytes( n );
    return Base64.getUrlEncoder().withoutPadding().encodeToString( n );
  }

  private static String abbreviate( String s ) {
    return s.length() <= 300 ? s : s.substring( 0, 300 ) + "…";
  }
}
