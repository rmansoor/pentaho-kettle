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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.CartePluginInterface;

/**
 * {@code POST /kettle/trayDetails/} (CWDI-247): a run's steps or entries with their figures, and where they are drawn,
 * for the Tray page. Signed like {@code trayRun}. Body {@code {"kind": "trans" | "job", "carteId": "...",
 * "path": [{"name": "...", "copy": 0}], "layoutId": "..."}}; {@code path} leads into a job's sub-runs (see
 * {@link SubRuns}) and {@code layoutId} is the layout the caller already has, so it is only sent when it differs.
 * Answers 200, 404 {@code not_found} when no such run is on this worker, 404 {@code no_such_sub_run} when nothing is
 * known at that path, 400 for a bad body, 401 without Tray's signature, and 403 {@code http_refused} over plain http.
 * <p>
 * Step names and notes can hold anything a person typed, so this follows the log's rule: https only, unless
 * {@code log_allow_http} is Y. What is sent is picked field by field in {@link RunPicture}.
 */
@CarteServlet( id = "TrayDetailsServlet", name = "Tray details", description = "Returns a run's steps to Tray" )
public class TrayDetailsServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayDetails";
  /** Advertised in the registration so Tray knows it can ask this worker for a run's steps and layout. */
  public static final String CAPABILITY = "run-details";
  static final int MAX_PATH = 20;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** What is known of a place in a run. Separate so the servlet can be tested alone. */
  interface Details {
    /** Null when there is no such run. An empty map: the run is there, but nothing is known at that path. */
    Map<String, Object> read( String kind, String carteId, List<SubRuns.Part> path );
  }

  private final transient Supplier<Details> details;
  private final transient BooleanSupplier allowHttp;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;

  public TrayDetailsServlet() {
    this.details = () -> this::readInCarte;
    this.allowHttp = () -> {
      TrayRegistrationService running = TrayCarte.running();
      return running != null && running.config().isLogAllowHttp();
    };
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
  }

  TrayDetailsServlet( Details details, BooleanSupplier allowHttp, TraySignature signatures, Supplier<String> secret,
                      LongSupplier clock ) {
    this.details = () -> details;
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
        "this worker doesn't send run details over plain http; use https, or set log_allow_http ("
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
    List<SubRuns.Part> path = path( body.path( "path" ) );
    if ( path == null || "trans".equals( kind ) && !path.isEmpty() ) {
      badRequest( response, "path must be a list of at most " + MAX_PATH + " entries, each with a name and a copy number, "
        + "and only a job has one" );
      return;
    }
    Map<String, Object> found = details.get().read( kind, carteId, path );
    if ( found == null || found.isEmpty() ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND, found == null
        ? TrayCallGuard.error( "not_found", "no such " + kind + " on this worker" )
        : TrayCallGuard.error( "no_such_sub_run", "nothing is known of that entry: it hasn't run, ran elsewhere, or its "
          + "figures are gone" ) );
      return;
    }
    Map<String, Object> answer = new LinkedHashMap<>( found );
    Object layout = answer.remove( "layout" );
    if ( layout != null ) {
      String layoutId = idOf( layout );
      answer.put( "layoutId", layoutId );
      if ( !layoutId.equals( body.path( "layoutId" ).asText( null ) ) ) {
        answer.put( "layout", layout );
      }
    }
    TrayCallGuard.reply( response, HttpServletResponse.SC_OK, answer );
  }

  /** Null when it isn't a valid path; none is the run itself. */
  private static List<SubRuns.Part> path( JsonNode node ) {
    if ( node.isMissingNode() || node.isNull() ) {
      return List.of();
    }
    if ( !node.isArray() || node.size() > MAX_PATH ) {
      return null;
    }
    List<SubRuns.Part> path = new ArrayList<>();
    for ( JsonNode part : node ) {
      JsonNode name = part.path( "name" );
      JsonNode copy = part.path( "copy" );
      if ( !name.isTextual() || name.textValue().isEmpty() || !copy.isIntegralNumber() || !copy.canConvertToInt()
        || copy.intValue() < 0 ) {
        return null;
      }
      path.add( new SubRuns.Part( name.textValue(), copy.intValue() ) );
    }
    return path;
  }

  private static String idOf( Object layout ) throws IOException {
    try {
      byte[] hash = MessageDigest.getInstance( "SHA-256" ).digest( JSON.writeValueAsBytes( layout ) );
      return HexFormat.of().formatHex( hash, 0, 16 );
    } catch ( NoSuchAlgorithmException e ) {
      throw new IllegalStateException( e ); // every Java has SHA-256
    }
  }

  private static void badRequest( HttpServletResponse response, String message ) throws IOException {
    TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
      TrayCallGuard.error( "invalid_request", message ) );
  }

  private Map<String, Object> readInCarte( String kind, String carteId, List<SubRuns.Part> path ) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put( "kind", kind );
    if ( "trans".equals( kind ) ) {
      for ( CarteObjectEntry e : getTransformationMap().getTransformationObjects() ) {
        Trans trans = carteId.equals( e.getId() ) ? getTransformationMap().getTransformation( e ) : null;
        if ( trans != null ) {
          out.put( "state", RunPicture.state( trans ) );
          out.put( "layout", RunPicture.layout( trans.getTransMeta() ) );
          out.put( "steps", RunPicture.steps( trans ) );
          return out;
        }
      }
      return null;
    }
    for ( CarteObjectEntry e : getJobMap().getJobObjects() ) {
      Job job = carteId.equals( e.getId() ) ? getJobMap().getJob( e ) : null;
      if ( job != null ) {
        Map<String, Object> known = TrayJobStartExtensionPoint.SUB_RUNS.read( carteId, path );
        if ( known != null ) {
          return known;
        }
        if ( !path.isEmpty() ) {
          return Map.of();
        }
        // It hasn't started, or started before this worker knew Tray: the layout is all there is.
        out.put( "state", job.isStopped() ? "stopped" : job.isFinished() ? job.getErrors() > 0 ? "failed" : "finished"
          : job.isActive() ? "running" : "waiting" );
        out.put( "layout", RunPicture.layout( job.getJobMeta() ) );
        out.put( "entries", List.of() );
        return out;
      }
    }
    return null;
  }

  @Override
  public String toString() {
    return "Tray details";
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
