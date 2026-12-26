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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CartePluginInterface;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * {@code POST /kettle/trayRun}: Tray dispatches a job or transformation to this Carte (CWDI-189). It starts in the
 * background and the answer carries its Carte object id at once; Tray then follows it through the heartbeat's run
 * updates, which carry {@code TRAY_JOB_ID}. Behind Carte's own authentication, like every {@code /kettle/} servlet.
 * <p>
 * Answers JSON: {@code 200 {"carteId", "name"}}, or {@code {"error", "message"}} with 400 (bad request), 404 (the
 * file or repository object isn't there), 405 (not a POST), 500 (Kettle couldn't start it) or 503
 * {@code shutting_down} (this Carte is finishing its runs before it stops, CWDI-181).
 */
@CarteServlet( id = "TrayRunServlet", name = "Tray run", description = "Starts a job or transformation for Tray" )
public class TrayRunServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayRun";
  static final int MAX_BODY = TrayCallGuard.MAX_BODY;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Starts the run; separate so the servlet can be tested without Kettle running anything. */
  public interface RunStarter {
    Started start( TrayRunRequest request ) throws NotFoundException, KettleException, ServerRunClaim.Unreachable,
      ServerRunPackage.Refused;
  }

  public static final class Started {
    final String carteId;
    final String name;

    public Started( String carteId, String name ) {
      this.carteId = carteId;
      this.name = name;
    }
  }

  public static final class NotFoundException extends Exception {
    private static final long serialVersionUID = 1L;

    public NotFoundException( String message ) {
      super( message );
    }
  }

  private final transient Supplier<RunStarter> starter;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;
  private final transient BooleanSupplier serverRunsOnly;

  public TrayRunServlet() {
    this.starter = () -> new KettleRunStarter( getTransformationMap(), getJobMap(), getSocketRepository() );
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
    this.serverRunsOnly = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running != null && running.isServerRunsOnly();
    };
  }

  TrayRunServlet( RunStarter starter, TraySignature signatures, Supplier<String> secret, LongSupplier clock ) {
    this( starter, signatures, secret, clock, () -> false );
  }

  TrayRunServlet( RunStarter starter, TraySignature signatures, Supplier<String> secret, LongSupplier clock,
                  BooleanSupplier serverRunsOnly ) {
    this.serverRunsOnly = serverRunsOnly;
    this.starter = () -> starter;
    this.signatures = signatures;
    this.secret = secret;
    this.clock = clock;
  }

  @Override
  public void doGet( HttpServletRequest request, HttpServletResponse response ) throws IOException {
    if ( isJettyMode() && !request.getContextPath().startsWith( CONTEXT_PATH ) ) {
      return;
    }
    byte[] raw = TrayCallGuard.accept( request, response, signatures, secret, clock );
    if ( raw == null ) {
      return;
    }
    TrayRunRequest run;
    try {
      JsonNode body = JSON.readTree( raw );
      run = TrayRunRequest.parse( body );
    } catch ( JsonProcessingException e ) {
      reply( response, HttpServletResponse.SC_BAD_REQUEST, error( "invalid_request", "the body is not valid JSON" ) );
      return;
    } catch ( IllegalArgumentException e ) {
      reply( response, HttpServletResponse.SC_BAD_REQUEST, error( "invalid_request", e.getMessage() ) );
      return;
    }
    if ( run.isServerRun() && !serverRunsOnly.getAsBoolean() ) {
      reply( response, HttpServletResponse.SC_CONFLICT,
        error( "server_runs_off", "this worker isn't set up for runs of the Pentaho Server (server_runs_only)" ) );
      return;
    }
    if ( !run.isServerRun() && serverRunsOnly.getAsBoolean() ) {
      // Checked here, not only in Tray: whoever can send this worker a job can't make it run a file.
      reply( response, HttpServletResponse.SC_CONFLICT,
        error( "server_runs_only", "this worker takes runs of the Pentaho Server only" ) );
      return;
    }
    MemoryGuard.Refusal memoryHigh = MemoryGuard.admission.apply( run );
    if ( memoryHigh != null ) {
      // CWDI-445: Tray leaves this worker alone for a while and gives the job to another; the try doesn't count.
      Map<String, Object> answer = error( "memory_high", memoryHigh.message() );
      answer.put( "retryAfterSeconds", memoryHigh.retryAfterSeconds() );
      logBasic( "Tray job " + run.trayJobId + " refused: " + memoryHigh.message() );
      reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, answer );
      return;
    }
    if ( !RunGate.enter() ) {
      // Tray gives the job to another worker, or to this one once it is back, and the try doesn't count.
      if ( RunGate.isPaused() ) {
        Map<String, Object> answer = error( "restarting", "this worker is restarting and takes no new jobs for now" );
        answer.put( "retryAfterSeconds", 30 );
        reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, answer );
        return;
      }
      reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE,
        error( "shutting_down", "this worker is shutting down and takes no new jobs" ) );
      return;
    }
    try {
      Started started = starter.get().start( run );
      logBasic( "Tray job " + run.trayJobId + " started as " + run.kind.name().toLowerCase() + " '" + started.name
        + "' (" + started.carteId + ")" );
      Map<String, Object> ok = new LinkedHashMap<>();
      ok.put( "carteId", started.carteId );
      ok.put( "name", started.name );
      reply( response, HttpServletResponse.SC_OK, ok );
    } catch ( NotFoundException e ) {
      reply( response, HttpServletResponse.SC_NOT_FOUND, error( "not_found", e.getMessage() ) );
    } catch ( ServerRunClaim.Busy e ) {
      // CWDI-435: busy, not unreachable. The code stays server_unreachable so a Tray older than this still asks again
      // later; a newer one reads busy and Retry-After and doesn't count it as the server being down.
      logBasic( "Tray job " + run.trayJobId + ": " + e.getMessage() );
      Map<String, Object> answer = error( "server_unreachable", e.getMessage() );
      answer.put( "busy", true );
      answer.put( "retryAfterSeconds", e.retryAfterSeconds() );
      response.setHeader( "Retry-After", Integer.toString( e.retryAfterSeconds() ) );
      reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, answer );
    } catch ( ServerRunClaim.Unreachable e ) {
      // Tray tries again later, here too: nothing is wrong with the run or this worker.
      logError( "Tray job " + run.trayJobId + ": " + e.getMessage() );
      reply( response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, error( "server_unreachable", e.getMessage() ) );
    } catch ( ServerRunPackage.Refused e ) {
      logError( "Tray job " + run.trayJobId + ": " + e.getMessage() );
      reply( response, HttpServletResponse.SC_CONFLICT, error( "package_refused", e.getMessage() ) );
    } catch ( RunCannotStart e ) {
      // The pipeline's own problem (CWDI-387): Tray fails the job instead of trying another worker.
      logError( "Tray job " + run.trayJobId + " can't start: " + e.plain() );
      Map<String, Object> answer = error( "cannot_start", e.plain() );
      answer.put( "reason", e.reason() );
      if ( !e.types().isEmpty() ) {
        answer.put( "types", e.types() ); // CWBA-817: the connector types, for the run's reason
      }
      reply( response, 422, answer );
    } catch ( KettleException | RuntimeException e ) {
      logError( "Tray job " + run.trayJobId + " could not start", e );
      reply( response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
        error( "start_failed", e.getMessage() == null ? e.getClass().getSimpleName() : RunMasks.mask( e.getMessage().trim() ) ) );
    } finally {
      RunGate.leave();
    }
  }

  private static Map<String, Object> error( String code, String message ) {
    return TrayCallGuard.error( code, message );
  }

  private static void reply( HttpServletResponse response, int status, Map<String, Object> body ) throws IOException {
    TrayCallGuard.reply( response, status, body );
  }

  @Override
  public String toString() {
    return "Tray run";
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
