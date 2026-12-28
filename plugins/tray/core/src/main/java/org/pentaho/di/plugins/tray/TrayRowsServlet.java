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

import com.crosswalkdata.helix.tray.scan.ArrowScanWriter;
import com.crosswalkdata.helix.tray.scan.ScanSpec;
import com.crosswalkdata.helix.tray.scan.SourcePushDown;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CartePluginInterface;

/**
 * {@code POST /kettle/trayRows/} (CWDI-332): runs a transformation on this worker and sends back the rows one of its
 * steps writes, so a report or dashboard can read a transformation that runs on a worker. Signed by Tray like
 * {@code trayRun}; Tray decides who may ask, with the same rules as for submitting a run.
 * <p>
 * The body is a {@code trayRun} body (see {@link TrayRunRequest}; {@code kind} must be {@code trans}) plus
 * {@code "step"}, the step whose rows are wanted, and the limits {@code maxRows}, {@code maxBytes} and
 * {@code maxSeconds}. The transformation is loaded by the same code as a run, so the same paths and repository rules
 * apply. The answer, if it starts, is 200 with JSON lines:
 * <pre>
 * {"fields":[{"name":"id","type":"Integer","length":9,"precision":0}, ...]}
 * [1,"a",...]
 * ...
 * {"end":true,"rows":2,"truncated":false,"stoppedBy":null,"error":null}
 * </pre>
 * {@code truncated} says a limit was reached ({@code stoppedBy}: {@code maxRows}, {@code maxBytes} or
 * {@code maxSeconds}) and the transformation was stopped. When the caller goes away, the transformation stops too.
 * Before the rows start: 400 for a bad body, 401 without Tray's signature, 403 {@code http_refused} over plain http,
 * 404 when the transformation or step isn't there, 503 while the worker shuts down, 500 when it can't start.
 * <p>
 * Rows are data, so like run logs they only go out over https unless {@code log_allow_http} is Y. Nothing is logged
 * of the values, and nothing is kept.
 */
@CarteServlet( id = "TrayRowsServlet", name = "Tray rows", description = "Returns a transformation's rows to Tray" )
public class TrayRowsServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayRows";
  /** Advertised in the registration, under the same rule as run logs. */
  public static final String CAPABILITY = "rows";
  /** Ceilings this worker accepts whatever Tray asks: Tray's own settings are lower. */
  static final long MAX_ROWS = 10_000_000L;
  static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
  static final long MAX_SECONDS = 3600L;
  private static final ObjectMapper JSON = new ObjectMapper();
  /** Reads going on now; they count as busy slots in the heartbeat. */
  private static final AtomicInteger ACTIVE = new AtomicInteger();

  /** Starts the transformation and feeds the step's rows in; separate so the servlet can be tested alone. */
  interface Opener {
    /**
     * Loads and prepares the transformation. Nothing runs until {@link Reading#start}.
     *
     * @throws TrayRunServlet.NotFoundException when the transformation or the step isn't there
     */
    Reading open( TrayRunRequest request, String step, RowFeed feed )
      throws TrayRunServlet.NotFoundException, KettleException;

    /** For a data service scan (CWDI-492); {@code scan} is null for plain rows. */
    default Reading open( TrayRunRequest request, String step, RowFeed feed, ScanSpec scan )
      throws TrayRunServlet.NotFoundException, KettleException {
      if ( scan != null ) {
        throw new KettleException( "this opener reads no scans" );
      }
      return open( request, step, feed );
    }
  }

  /** A prepared transformation. */
  interface Reading {
    /** The step's fields: name, type, length and precision. */
    List<Map<String, Object>> fields();

    void start() throws KettleException;

    /** Stops it, if it is still running, and lets go of what it holds. Called once, always. */
    void stop();

    /** What a scan's push-down did; null for plain rows. */
    default SourcePushDown.Outcome pushDown() {
      return null;
    }
  }

  record Limits( long maxRows, long maxBytes, long maxSeconds ) {
  }

  private final transient Supplier<Opener> opener;
  private final transient BooleanSupplier allowHttp;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;
  private final transient LongSupplier millis;
  /** As for runs: a worker for runs of the Pentaho Server reads no file or repository pipeline, and the other way round. */
  private final transient BooleanSupplier serverRunsOnly;
  /** The worker's slots: reads going on at once never pass them, whatever Tray last saw in a heartbeat. */
  private final transient IntSupplier slots;

  public TrayRowsServlet() {
    this.opener = () -> new KettleRowOpener( getTransformationMap().getSlaveServerConfig() );
    this.allowHttp = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running != null && running.config().isLogAllowHttp();
    };
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
    this.millis = System::currentTimeMillis;
    this.serverRunsOnly = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running != null && running.isServerRunsOnly();
    };
    this.slots = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running == null ? Integer.MAX_VALUE : running.config().getSlots();
    };
  }

  TrayRowsServlet( Opener opener, BooleanSupplier allowHttp, TraySignature signatures, Supplier<String> secret,
                   LongSupplier clock, LongSupplier millis ) {
    this( opener, allowHttp, signatures, secret, clock, millis, () -> false, () -> Integer.MAX_VALUE );
  }

  TrayRowsServlet( Opener opener, BooleanSupplier allowHttp, TraySignature signatures, Supplier<String> secret,
                   LongSupplier clock, LongSupplier millis, BooleanSupplier serverRunsOnly, IntSupplier slots ) {
    this.serverRunsOnly = serverRunsOnly;
    this.slots = slots;
    this.opener = () -> opener;
    this.allowHttp = allowHttp;
    this.signatures = signatures;
    this.secret = secret;
    this.clock = clock;
    this.millis = millis;
  }

  /** Rows being read now, for the heartbeat's busy slots. */
  static int active() {
    return ACTIVE.get();
  }

  @Override
  public void doGet( HttpServletRequest request, HttpServletResponse response ) throws IOException {
    if ( isJettyMode() && !request.getContextPath().startsWith( CONTEXT_PATH ) ) {
      return;
    }
    response.setHeader( "Cache-Control", "no-store" );
    byte[] raw = TrayCallGuard.accept( request, response, signatures, secret, clock );
    if ( raw == null ) {
      return;
    }
    if ( !request.isSecure() && !allowHttp.getAsBoolean() ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_FORBIDDEN, TrayCallGuard.error( "http_refused",
        "this worker doesn't send rows over plain http; use https, or set log_allow_http ("
          + TrayConfig.ENV_LOG_ALLOW_HTTP + ") to Y" ) );
      return;
    }
    TrayRunRequest run;
    String step;
    Limits limits;
    ScanSpec scan;
    try {
      JsonNode body = JSON.readTree( raw );
      if ( body != null && body.path( "kept" ).asBoolean( false ) ) {
        kept( body, response ); // CWDI-329: loads and runs nothing
        return;
      }
      run = TrayRunRequest.parse( body );
      if ( run.kind != TrayRunRequest.Kind.TRANS ) {
        throw new IllegalArgumentException( "kind must be trans: only a transformation's step has rows" );
      }
      step = body.path( "step" ).isTextual() ? body.path( "step" ).asText().trim() : "";
      if ( step.isEmpty() || step.length() > 255 ) {
        throw new IllegalArgumentException( "step is required: the name of the step whose rows are wanted" );
      }
      limits = new Limits( limit( body, "maxRows", MAX_ROWS ), limit( body, "maxBytes", MAX_BYTES ),
        limit( body, "maxSeconds", MAX_SECONDS ) );
      String format = body.path( "format" ).asText( "ndjson" );
      if ( !format.equals( "ndjson" ) && !format.equals( "arrow" ) ) {
        throw new IllegalArgumentException( "format must be ndjson or arrow" );
      }
      boolean hasScan = body.has( "scan" ) && !body.path( "scan" ).isNull();
      if ( hasScan != format.equals( "arrow" ) ) {
        throw new IllegalArgumentException( "a data service scan is sent as arrow, and only a scan is" );
      }
      scan = hasScan ? ScanSpec.parse( body.path( "scan" ) ) : null;
    } catch ( JsonProcessingException e ) {
      badRequest( response, "the body is not valid JSON" );
      return;
    } catch ( IllegalArgumentException e ) {
      badRequest( response, e.getMessage() );
      return;
    }
    if ( run.isServerRun() && !serverRunsOnly.getAsBoolean() ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_CONFLICT, TrayCallGuard.error( "server_runs_off",
        "this worker isn't set up for runs of the Pentaho Server (server_runs_only)" ) );
      return;
    }
    if ( !run.isServerRun() && serverRunsOnly.getAsBoolean() ) {
      // Checked here, not only in Tray, as for runs: whoever can call this worker can't make it read a file.
      TrayCallGuard.reply( response, HttpServletResponse.SC_CONFLICT, TrayCallGuard.error( "server_runs_only",
        "this worker takes runs of the Pentaho Server only" ) );
      return;
    }
    String memoryHigh = MemoryGuard.refusal(); // the heap only: a read takes no part in the runs' budget
    if ( memoryHigh != null ) {
      busy( response, "memory_high", memoryHigh, MemoryGuard.RETRY_AFTER_SECONDS );
      return;
    }
    if ( !takeSlot() ) {
      busy( response, "busy", "this worker reads rows in all of its " + slots.getAsInt() + " slots now", 5 );
      return;
    }
    if ( !RunGate.enter() ) {
      ACTIVE.decrementAndGet();
      TrayCallGuard.reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
        TrayCallGuard.error( "shutting_down", "this worker is shutting down and takes no new work" ) );
      return;
    }
    RowFeed feed = new RowFeed();
    Reading reading;
    try {
      try {
        reading = opener.get().open( run, step, feed, scan );
      } catch ( TrayRunServlet.NotFoundException e ) {
        TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND,
          TrayCallGuard.error( "not_found", e.getMessage() ) );
        return;
      } catch ( KettleException | RuntimeException e ) {
        logError( "Tray rows " + run.trayJobId + " could not start", e );
        TrayCallGuard.reply( response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
          TrayCallGuard.error( "start_failed", message( e ) ) );
        return;
      } finally {
        RunGate.leave();
      }
      try {
        if ( scan != null ) {
          streamArrow( run, step, scan, reading, feed, limits, response );
        } else {
          stream( run, step, reading, feed, limits, response );
        }
      } finally {
        feed.close();
        reading.stop();
      }
    } finally {
      ACTIVE.decrementAndGet();
    }
  }

  /** One more read, unless the reads going on already fill the worker's slots. */
  private boolean takeSlot() {
    int limit = Math.max( 1, slots.getAsInt() );
    while ( true ) {
      int now = ACTIVE.get();
      if ( now >= limit ) {
        return false;
      }
      if ( ACTIVE.compareAndSet( now, now + 1 ) ) {
        return true;
      }
    }
  }

  private static void busy( HttpServletResponse response, String code, String message, int retryAfterSeconds )
    throws IOException {
    Map<String, Object> answer = TrayCallGuard.error( code, message );
    answer.put( "retryAfterSeconds", retryAfterSeconds );
    response.setHeader( "Retry-After", Integer.toString( retryAfterSeconds ) );
    TrayCallGuard.reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, answer );
  }

  /** The same answer for every job without rows here, so a caller can't tell which jobs exist. */
  static final String NO_ROWS = "this worker has no kept rows for that job";

  /**
   * The rows a preview of the Pentaho Server kept (CWDI-329), handed over once: waits until the run ended or
   * {@code maxSeconds} passed, then sends what there is and frees it, even if the caller goes away.
   */
  private void kept( JsonNode body, HttpServletResponse response ) throws IOException {
    String trayJobId = body.path( "trayJobId" ).isTextual() ? body.path( "trayJobId" ).asText() : "";
    long maxBytes;
    long maxSeconds;
    try {
      if ( trayJobId.isEmpty() || trayJobId.length() > 64 ) {
        throw new IllegalArgumentException( "trayJobId is required" );
      }
      maxBytes = limit( body, "maxBytes", MAX_BYTES );
      maxSeconds = limit( body, "maxSeconds", MAX_SECONDS );
    } catch ( IllegalArgumentException e ) {
      badRequest( response, e.getMessage() );
      return;
    }
    if ( !RunGate.enter() ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
        TrayCallGuard.error( "shutting_down", "this worker is shutting down and takes no new work" ) );
      return;
    }
    PreviewRows.Kept k;
    try {
      k = PreviewRows.find( trayJobId );
    } finally {
      RunGate.leave();
    }
    if ( k == null ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND, TrayCallGuard.error( "not_found", NO_ROWS ) );
      return;
    }
    ACTIVE.incrementAndGet();
    try {
      boolean ended;
      try {
        ended = k.awaitEnd( maxSeconds * 1000 );
      } catch ( InterruptedException e ) {
        Thread.currentThread().interrupt();
        return;
      }
      if ( !PreviewRows.take( trayJobId, k ) ) { // another read had them, or they were freed meanwhile
        TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND, TrayCallGuard.error( "not_found", NO_ROWS ) );
        return;
      }
      sendKept( trayJobId, k, ended, maxBytes, response );
    } finally {
      ACTIVE.decrementAndGet();
    }
  }

  private void sendKept( String trayJobId, PreviewRows.Kept k, boolean ended, long maxBytes,
                         HttpServletResponse response ) {
    long rows = 0;
    String stoppedBy = ended ? ( k.full() ? "maxRows" : null ) : "maxSeconds";
    try {
      response.setStatus( HttpServletResponse.SC_OK );
      response.setContentType( "application/x-ndjson" );
      response.setCharacterEncoding( "UTF-8" );
      OutputStream out = response.getOutputStream();
      write( out, JSON.writeValueAsString( Map.of( "fields", k.fields ) ) );
      long bytes = 0;
      for ( String json : k.rows() ) {
        byte[] line = ( json + "\n" ).getBytes( StandardCharsets.UTF_8 );
        if ( bytes + line.length > maxBytes ) {
          stoppedBy = "maxBytes";
          break;
        }
        out.write( line );
        bytes += line.length;
        rows++;
      }
      Map<String, Object> end = new LinkedHashMap<>();
      end.put( "end", true );
      end.put( "rows", rows );
      end.put( "truncated", stoppedBy != null );
      end.put( "stoppedBy", stoppedBy );
      end.put( "error", ended ? k.error() : null );
      write( out, JSON.writeValueAsString( end ) );
      out.flush();
      logBasic( "Tray preview " + trayJobId + ": " + rows + " kept rows sent"
        + ( stoppedBy == null ? "" : ", stopped by " + stoppedBy ) );
    } catch ( IOException e ) {
      // The caller went away; the rows are freed all the same, since Tray doesn't come back for a part.
      logBasic( "Tray preview " + trayJobId + ": the caller went away after " + rows + " rows" );
    }
  }

  private void stream( TrayRunRequest run, String step, Reading reading, RowFeed feed, Limits limits,
                       HttpServletResponse response ) throws IOException {
    try {
      reading.start();
    } catch ( KettleException | RuntimeException e ) {
      logError( "Tray rows " + run.trayJobId + " could not start", e );
      TrayCallGuard.reply( response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
        TrayCallGuard.error( "start_failed", message( e ) ) );
      return;
    }
    response.setStatus( HttpServletResponse.SC_OK );
    response.setContentType( "application/x-ndjson" );
    response.setCharacterEncoding( "UTF-8" );
    OutputStream out = response.getOutputStream();
    long rows = 0;
    long bytes = 0;
    String stoppedBy = null;
    String error = null;
    long deadline = millis.getAsLong() + limits.maxSeconds() * 1000;
    try {
      write( out, JSON.writeValueAsString( Map.of( "fields", reading.fields() ) ) );
      out.flush();
      while ( true ) {
        long left = deadline - millis.getAsLong();
        RowFeed.Item item = left <= 0 ? null : feed.take( Math.min( left, 1000 ) );
        if ( item == null ) {
          if ( millis.getAsLong() >= deadline ) {
            stoppedBy = "maxSeconds";
            break;
          }
          out.flush(); // a quiet moment: send what has come so far
          continue;
        }
        if ( item instanceof RowFeed.End end ) {
          error = end.error();
          break;
        }
        if ( rows >= limits.maxRows() ) {
          stoppedBy = "maxRows"; // one row more than allowed came, so there were more
          break;
        }
        byte[] line = ( ( (RowFeed.Row) item ).json() + "\n" ).getBytes( StandardCharsets.UTF_8 );
        if ( bytes + line.length > limits.maxBytes() ) {
          stoppedBy = "maxBytes";
          break;
        }
        out.write( line );
        bytes += line.length;
        rows++;
      }
      Map<String, Object> end = new LinkedHashMap<>();
      end.put( "end", true );
      end.put( "rows", rows );
      end.put( "truncated", stoppedBy != null );
      end.put( "stoppedBy", stoppedBy );
      end.put( "error", error );
      write( out, JSON.writeValueAsString( end ) );
      out.flush();
      logBasic( "Tray rows " + run.trayJobId + ": " + rows + " rows of step '" + step + "'"
        + ( stoppedBy == null ? "" : ", stopped by " + stoppedBy ) + ( error == null ? "" : ", failed" ) );
    } catch ( IOException e ) {
      // The caller went away; the finally block stops the transformation.
      logBasic( "Tray rows " + run.trayJobId + ": the caller went away after " + rows + " rows" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * A data service scan's rows (CWDI-492): an Arrow IPC stream of the declared columns, then one JSON end line. A batch
   * goes out every {@link ArrowScanWriter#BATCH_ROWS} rows, or sooner when the pipeline is quiet. At the scan's limit
   * the pipeline stops and the scan ends normally: the query needs no more. A limit of Tray's is reported as such,
   * and Tray makes it an error.
   */
  private void streamArrow( TrayRunRequest run, String step, ScanSpec scan, Reading reading, RowFeed feed,
                            Limits limits, HttpServletResponse response ) throws IOException {
    try {
      reading.start();
    } catch ( KettleException | RuntimeException e ) {
      logError( "Tray scan " + run.trayJobId + " could not start", e );
      TrayCallGuard.reply( response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
        TrayCallGuard.error( "start_failed", message( e ) ) );
      return;
    }
    response.setStatus( HttpServletResponse.SC_OK );
    response.setContentType( "application/vnd.apache.arrow.stream" );
    OutputStream out = response.getOutputStream();
    long rows = 0;
    String stoppedBy = null;
    String error = null;
    long deadline = millis.getAsLong() + limits.maxSeconds() * 1000;
    // The query's LIMIT: the scan's own (no filter at all), or after a push-down that applied every filter (CWDI-511).
    SourcePushDown.Outcome applied = reading.pushDown();
    long stopAt = scan.limit > 0 ? scan.limit : applied == null ? 0 : applied.stopAfter();
    try ( ArrowScanWriter arrow = new ArrowScanWriter( scan.columns, out ) ) {
      arrow.start();
      while ( true ) {
        if ( stopAt > 0 && rows >= stopAt ) {
          break; // the query needs no more; the finally block stops the pipeline
        }
        long left = deadline - millis.getAsLong();
        RowFeed.Item item = left <= 0 ? null : feed.take( Math.min( left, 200 ) );
        if ( item == null ) {
          if ( millis.getAsLong() >= deadline ) {
            stoppedBy = "maxSeconds";
            break;
          }
          arrow.flush(); // a quiet moment: send what has come so far
          continue;
        }
        if ( item instanceof RowFeed.End end ) {
          error = end.error();
          break;
        }
        if ( !( item instanceof RowFeed.Values v ) ) {
          error = "the scan got a row it can't send";
          break;
        }
        if ( rows >= limits.maxRows() ) {
          stoppedBy = "maxRows";
          break;
        }
        if ( arrow.bytes() > limits.maxBytes() ) {
          stoppedBy = "maxBytes";
          break;
        }
        arrow.add( v.values() );
        rows++;
        if ( arrow.pending() >= ArrowScanWriter.BATCH_ROWS ) {
          arrow.flush();
        }
      }
      arrow.end();
      SourcePushDown.Outcome pd = reading.pushDown();
      Map<String, Object> end = new LinkedHashMap<>();
      end.put( "end", true );
      end.put( "rows", rows );
      end.put( "truncated", stoppedBy != null );
      end.put( "stoppedBy", stoppedBy );
      end.put( "error", error );
      if ( pd != null ) {
        end.put( "pushDown", Map.of( "state", pd.state(), "notes", pd.notes() ) );
      }
      write( out, JSON.writeValueAsString( end ) );
      out.flush();
      logBasic( "Tray scan " + run.trayJobId + " of service " + scan.service + ": " + rows + " rows of step '" + step
        + "'" + ( pd == null ? "" : ", push-down " + pd.state() + " " + pd.notes() )
        + ( stoppedBy == null ? "" : ", stopped by " + stoppedBy ) + ( error == null ? "" : ", failed" ) );
    } catch ( IOException e ) {
      // The caller went away; the finally block stops the pipeline.
      logBasic( "Tray scan " + run.trayJobId + ": the caller went away after " + rows + " rows" );
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    } catch ( RuntimeException e ) {
      // A value Arrow refused, or memory: the stream breaks off without its end line, which Tray reports as an error.
      logError( "Tray scan " + run.trayJobId + " broke off", e );
    }
  }

  private static void write( OutputStream out, String line ) throws IOException {
    out.write( ( line + "\n" ).getBytes( StandardCharsets.UTF_8 ) );
  }

  /** A whole number from 1 to {@code ceiling}; required, because Tray always says. */
  private static long limit( JsonNode body, String field, long ceiling ) {
    JsonNode v = body.path( field );
    if ( !v.isIntegralNumber() || !v.canConvertToLong() || v.longValue() < 1 || v.longValue() > ceiling ) {
      throw new IllegalArgumentException( field + " must be a whole number from 1 to " + ceiling );
    }
    return v.longValue();
  }

  private static String message( Exception e ) {
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().trim();
  }

  private static void badRequest( HttpServletResponse response, String message ) throws IOException {
    TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
      TrayCallGuard.error( "invalid_request", message ) );
  }

  @Override
  public String toString() {
    return "Tray rows";
  }

  @Override
  public String getService() {
    return CONTEXT_PATH + " (" + toString() + ")";
  }

  @Override
  public String getContextPath() {
    return CONTEXT_PATH;
  }
}
