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
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.CartePluginInterface;

/**
 * {@code POST /kettle/trayLog/} (CWDI-230): part of a run's log, for the Tray page, signed like {@code trayRun} so the
 * admin needs no Carte login. Body {@code {"kind": "trans" | "job", "carteId": "...", "fromLine": 0}}; answers 200
 * {@code {"text", "nextLine", "truncated", "more", "running"}} (see {@link RunLogReader}), 404 when no such run is on
 * this worker, 400 for a bad body, 401 without Tray's signature, and 403 {@code http_refused} over plain http.
 * <p>
 * Tray's signature protects the request, not the answer, and logs can hold host names, SQL and passwords. So the log
 * only goes out over https unless {@code log_allow_http} is Y. Nothing is cached: every answer says
 * {@code Cache-Control: no-store}, and Carte's own status cache isn't used.
 */
@CarteServlet( id = "TrayLogServlet", name = "Tray log", description = "Returns a run's log to Tray" )
public class TrayLogServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayLog";
  /** Advertised in the registration so Tray knows it can ask this worker for run logs. */
  public static final String CAPABILITY = "run-log";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** A run on this Carte: its log channel, when that was made (null if unknown), and whether the run is going. */
  record Run( String channelId, Date since, boolean running ) {
  }

  /** The run with this Carte id, or null. Separate so the servlet can be tested alone. */
  interface Runs {
    Run find( String kind, String carteId );
  }

  private final transient Supplier<Runs> runs;
  private final transient Supplier<RunLogReader> reader;
  private final transient BooleanSupplier allowHttp;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;

  public TrayLogServlet() {
    this.runs = () -> this::findInCarte;
    this.reader = () -> new RunLogReader( KettleLogStore.getAppender(), RunLogReader.MAX_BYTES );
    this.allowHttp = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running != null && running.config().isLogAllowHttp();
    };
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
  }

  TrayLogServlet( Runs runs, RunLogReader reader, BooleanSupplier allowHttp, TraySignature signatures,
                  Supplier<String> secret, LongSupplier clock ) {
    this.runs = () -> runs;
    this.reader = () -> reader;
    this.allowHttp = allowHttp;
    this.signatures = signatures;
    this.secret = secret;
    this.clock = clock;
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
        "this worker doesn't send run logs over plain http; use https, or set log_allow_http ("
          + TrayConfig.ENV_LOG_ALLOW_HTTP + ") to Y" ) );
      return;
    }
    JsonNode body;
    try {
      body = JSON.readTree( raw );
    } catch ( IOException e ) {
      badRequest( response, "the body is not valid JSON" );
      return;
    }
    String kind = body == null ? null : body.path( "kind" ).asText( null );
    String carteId = body == null ? null : body.path( "carteId" ).asText( null );
    if ( !"trans".equals( kind ) && !"job".equals( kind ) || carteId == null || carteId.isBlank()
      || carteId.length() > 128 ) {
      badRequest( response, "kind must be trans or job, and carteId is required" );
      return;
    }
    JsonNode from = body.path( "fromLine" );
    if ( !from.isMissingNode() && !( from.isIntegralNumber() && from.canConvertToInt() && from.intValue() >= 0 ) ) {
      badRequest( response, "fromLine must be a whole number of at least 0" );
      return;
    }
    // Whether it's running is read before the log, so an ended run's answer has its last lines.
    Run run = runs.get().find( kind, carteId );
    if ( run == null ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND,
        TrayCallGuard.error( "not_found", "no such " + kind + " on this worker" ) );
      return;
    }
    RunLogReader.Page page = reader.get().read( run.channelId(), run.since(), from.asInt( 0 ) );
    Map<String, Object> ok = new LinkedHashMap<>();
    ok.put( "text", page.text() );
    ok.put( "nextLine", page.nextLine() );
    ok.put( "truncated", page.truncated() );
    ok.put( "more", page.more() );
    ok.put( "running", run.running() );
    TrayCallGuard.reply( response, HttpServletResponse.SC_OK, ok );
  }

  private static void badRequest( HttpServletResponse response, String message ) throws IOException {
    TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
      TrayCallGuard.error( "invalid_request", message ) );
  }

  private Run findInCarte( String kind, String carteId ) {
    if ( "trans".equals( kind ) ) {
      for ( CarteObjectEntry e : getTransformationMap().getTransformationObjects() ) {
        if ( carteId.equals( e.getId() ) ) {
          Trans trans = getTransformationMap().getTransformation( e );
          return trans == null ? null : run( trans.getLogChannelId(), !trans.isFinishedOrStopped() );
        }
      }
      return null;
    }
    for ( CarteObjectEntry e : getJobMap().getJobObjects() ) {
      if ( carteId.equals( e.getId() ) ) {
        Job job = getJobMap().getJob( e );
        return job == null ? null : run( job.getLogChannelId(), !job.isFinished() && !job.isStopped() );
      }
    }
    return null;
  }

  private static Run run( String channelId, boolean running ) {
    LoggingObjectInterface channel = LoggingRegistry.getInstance().getLoggingObject( channelId );
    return new Run( channelId, channel == null ? null : channel.getRegistrationDate(), running );
  }

  @Override
  public String toString() {
    return "Tray log";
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
