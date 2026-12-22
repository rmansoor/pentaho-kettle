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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.CartePluginInterface;

/**
 * {@code POST /kettle/trayStop/} (CWDI-217): stops a run Tray started, signed like {@code trayRun}, so Tray needs no
 * Carte login to time out or cancel a job. Body {@code {"kind": "trans" | "job", "carteId": "..."}}; answers 200
 * {@code {"stopped": true}}, 404 when no such run is on this worker, 400 for a bad body, 401 without Tray's
 * signature.
 */
@CarteServlet( id = "TrayStopServlet", name = "Tray stop", description = "Stops a job or transformation for Tray" )
public class TrayStopServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayStop";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Stops the run with this Carte id; false when there's none. Separate so the servlet can be tested alone. */
  public interface Stopper {
    boolean stop( String kind, String carteId );
  }

  private final transient Supplier<Stopper> stopper;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;

  public TrayStopServlet() {
    this.stopper = () -> this::stopInCarte;
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
  }

  TrayStopServlet( Stopper stopper, TraySignature signatures, Supplier<String> secret, LongSupplier clock ) {
    this.stopper = () -> stopper;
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
    String kind;
    String carteId;
    try {
      JsonNode body = JSON.readTree( raw );
      kind = body == null ? null : body.path( "kind" ).asText( null );
      carteId = body == null ? null : body.path( "carteId" ).asText( null );
    } catch ( IOException e ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
        TrayCallGuard.error( "invalid_request", "the body is not valid JSON" ) );
      return;
    }
    if ( !"trans".equals( kind ) && !"job".equals( kind ) || carteId == null || carteId.isBlank() || carteId.length() > 128 ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
        TrayCallGuard.error( "invalid_request", "kind must be trans or job, and carteId is required" ) );
      return;
    }
    if ( !stopper.get().stop( kind, carteId ) ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND,
        TrayCallGuard.error( "not_found", "no " + kind + " " + carteId + " on this worker" ) );
      return;
    }
    logBasic( "Tray stopped " + kind + " " + carteId );
    Map<String, Object> ok = new LinkedHashMap<>();
    ok.put( "stopped", true );
    TrayCallGuard.reply( response, HttpServletResponse.SC_OK, ok );
  }

  private boolean stopInCarte( String kind, String carteId ) {
    if ( "trans".equals( kind ) ) {
      for ( CarteObjectEntry e : getTransformationMap().getTransformationObjects() ) {
        if ( carteId.equals( e.getId() ) ) {
          org.pentaho.di.trans.Trans trans = getTransformationMap().getTransformation( e );
          if ( trans == null ) {
            return false;
          }
          trans.stopAll();
          return true;
        }
      }
      return false;
    }
    for ( CarteObjectEntry e : getJobMap().getJobObjects() ) {
      if ( carteId.equals( e.getId() ) ) {
        org.pentaho.di.job.Job job = getJobMap().getJob( e );
        if ( job == null ) {
          return false;
        }
        job.stopAll();
        return true;
      }
    }
    return false;
  }

  @Override
  public String toString() {
    return "Tray stop";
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
