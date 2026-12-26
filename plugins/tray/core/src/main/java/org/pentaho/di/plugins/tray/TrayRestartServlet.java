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
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CartePluginInterface;
import org.pentaho.di.www.CarteSingleton;
import org.pentaho.di.www.WebServer;

/**
 * {@code POST /kettle/trayRestart/} (CWDI-459): an admin on the Tray page restarts this worker in place
 * ({@link WorkerRestart}), or Tray asks whether it answers at all. Signed like every Tray call: the signature covers
 * the body and carries a time and a nonce, each accepted once within its window, so a call can't be sent again.
 *
 * <pre>{"action":"restart","requestedBy":"admin"}  202 {"stopping":2}; 409 already_restarting
 * {"action":"ping"}                           200 {"ok":true,"restarting":false}</pre>
 */
@CarteServlet( id = "TrayRestartServlet", name = "Tray restart",
  description = "Restarts this worker in place for Tray, or answers that it is there" )
public class TrayRestartServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayRestart";
  /** Advertised in the registration, so the page offers the button only where it works. */
  public static final String CAPABILITY = "worker-restart";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int MAX_NAME = 200;

  /** Restarts the worker. Separate so the servlet can be tested alone. */
  interface Restarter {
    /** The runs it stops, or null when a restart is already under way. */
    Integer restart( String requestedBy );

    boolean isRestarting();
  }

  private final transient Supplier<Restarter> restarter;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;

  public TrayRestartServlet() {
    this.restarter = TrayRestartServlet::inCarte;
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
  }

  TrayRestartServlet( Restarter restarter, TraySignature signatures, Supplier<String> secret, LongSupplier clock ) {
    this.restarter = () -> restarter;
    this.signatures = signatures;
    this.secret = secret;
    this.clock = clock;
  }

  /**
   * Whether Carte lets Tray's signed call reach this servlet: an older Carte asks for its own login on this path, so
   * the worker doesn't offer restarts there.
   */
  static boolean servedHere() {
    try {
      Object paths = WebServer.class.getField( "TRAY_PATHS" ).get( null );
      return paths instanceof List && ( (List<?>) paths ).contains( "trayRestart" );
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      return false;
    }
  }

  private static Restarter inCarte() {
    WorkerRestart restart = new WorkerRestart( WorkerRestart.carte( new LogChannel( "TrayRestart" ),
      CarteSingleton.getInstance().getTransformationMap(), CarteSingleton.getInstance().getJobMap() ),
      new LogChannel( "TrayRestart" ) );
    Executor background = task -> {
      Thread t = new Thread( task, "TrayRestart" );
      t.setDaemon( true );
      t.start();
    };
    return new Restarter() {
      @Override public Integer restart( String requestedBy ) {
        return restart.start( requestedBy, background );
      }

      @Override public boolean isRestarting() {
        return restart.isRestarting();
      }
    };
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
    JsonNode body;
    try {
      body = JSON.readTree( raw );
    } catch ( IOException e ) {
      badRequest( response );
      return;
    }
    String action = body == null || !body.isObject() ? null : body.path( "action" ).asText( null );
    Restarter r = restarter.get();
    if ( "ping".equals( action ) ) {
      Map<String, Object> answer = new LinkedHashMap<>();
      answer.put( "ok", true );
      answer.put( "restarting", r.isRestarting() );
      TrayCallGuard.reply( response, HttpServletResponse.SC_OK, answer );
      return;
    }
    if ( !"restart".equals( action ) ) {
      badRequest( response );
      return;
    }
    String by = body.path( "requestedBy" ).asText( "" ).replaceAll( "\\p{Cntrl}", "?" );
    by = by.isBlank() ? "an admin" : by.length() > MAX_NAME ? by.substring( 0, MAX_NAME ) : by;
    Integer stopping = r.restart( by );
    if ( stopping == null ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_CONFLICT,
        TrayCallGuard.error( "already_restarting", "this worker is already restarting" ) );
      return;
    }
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put( "stopping", stopping );
    TrayCallGuard.reply( response, HttpServletResponse.SC_ACCEPTED, answer );
  }

  private static void badRequest( HttpServletResponse response ) throws IOException {
    TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
      TrayCallGuard.error( "invalid_request", "action must be restart or ping" ) );
  }

  @Override
  public String toString() {
    return "Tray restart";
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
