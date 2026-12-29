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
    if ( !finished.compareAndSet( false, true ) ) {
      return;
    }
    Map<String, Object> data = new LinkedHashMap<>();
    data.put( "state", state );
    offer( "end", Map.of( "type", "run" ), data );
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

  // ------------------------------------------------------------------ internals

  private void offer( String kind, Map<String, Object> source, Map<String, Object> data ) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put( "kind", kind );
    e.put( "at", System.currentTimeMillis() );
    if ( source != null ) {
      e.put( "source", source );
    }
    if ( data != null ) {
      e.put( "data", data );
    }
    if ( !queue.offer( e ) && warnedFull.compareAndSet( false, true ) ) {
      // Once per run: this log line must not itself flood the queue.
      log.logBasic( "Tray events: the queue is full, so some of this run's events are not sent" );
    }
  }

  private void drain() {
    while ( !queue.isEmpty() && !closed.get() ) {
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

  /** Sends up to {@link #MAX_BATCH} queued events in one signed push. */
  void flush() {
    List<Map<String, Object>> batch = new ArrayList<>( MAX_BATCH );
    queue.drainTo( batch, MAX_BATCH );
    if ( batch.isEmpty() ) {
      return;
    }
    String key = secret.get();
    if ( key == null ) {
      log.logDetailed( "Tray events: this worker has no Tray secret now; " + batch.size() + " events not sent" );
      return;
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
    }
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
