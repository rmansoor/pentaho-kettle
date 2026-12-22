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
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.pentaho.di.core.annotations.CarteServlet;
import org.pentaho.di.job.Job;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.www.BaseHttpServlet;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.CartePluginInterface;

/**
 * {@code POST /kettle/trayControl/} (CWDI-247): stops, pauses or resumes a run somebody chose on the Tray page, whoever
 * started it. Signed like {@code trayStop}, and like that only by Tray. Body {@code {"kind": "trans" | "job",
 * "carteId": "...", "action": "stop" | "pause" | "resume"}}; only a transformation can be paused.
 * <p>
 * Answers 200 {@code {"applied": true, "state": "..."}} with the state right after. {@code applied} is false when there
 * was nothing to do, such as stopping a run that has just ended. Stopping takes a while, because steps and entries
 * finish what they are in the middle of: until then the state is {@code stopping}. 404 when no such run is on this
 * worker, 400 for a bad body, 401 without Tray's signature.
 * <p>
 * {@code trayStop} stays as it is for Tray's own jobs: it only says that it was asked.
 */
@CarteServlet( id = "TrayControlServlet", name = "Tray control",
  description = "Stops, pauses or resumes a job or transformation for Tray" )
public class TrayControlServlet extends BaseHttpServlet implements CartePluginInterface {

  private static final long serialVersionUID = 1L;
  public static final String CONTEXT_PATH = "/kettle/trayControl";
  /** Advertised in the registration, so the page offers these only where they work. */
  public static final String CAPABILITY = "run-control";
  private static final Set<String> ACTIONS = Set.of( "stop", "pause", "resume" );
  private static final ObjectMapper JSON = new ObjectMapper();

  /** A run on this Carte. Separate so the servlet can be tested alone. */
  interface Run {
    /** waiting, running, paused, stopping, finished, failed or stopped. */
    String state();

    void stop();

    void pause();

    void resume();
  }

  /** Finds a run by kind and Carte id; null when there's none. */
  interface Finder {
    Run find( String kind, String carteId );
  }

  private final transient Supplier<Finder> finder;
  private final transient TraySignature signatures;
  private final transient Supplier<String> secret;
  private final transient LongSupplier clock;

  public TrayControlServlet() {
    this.finder = () -> this::findInCarte;
    this.signatures = TrayCallGuard.SIGNATURES;
    this.secret = TrayCallGuard.RUNNING_SECRET;
    this.clock = TrayCallGuard.SYSTEM_CLOCK;
  }

  TrayControlServlet( Finder finder, TraySignature signatures, Supplier<String> secret, LongSupplier clock ) {
    this.finder = () -> finder;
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
    JsonNode body;
    try {
      body = JSON.readTree( raw );
    } catch ( IOException e ) {
      badRequest( response, "the body is not valid JSON" );
      return;
    }
    String kind = body == null ? null : body.path( "kind" ).asText( null );
    String carteId = body == null ? null : body.path( "carteId" ).asText( null );
    String action = body == null ? null : body.path( "action" ).asText( null );
    if ( !"trans".equals( kind ) && !"job".equals( kind ) || carteId == null || carteId.isBlank()
      || carteId.length() > 128 || action == null || !ACTIONS.contains( action ) ) {
      badRequest( response, "kind must be trans or job, carteId is required, and action must be stop, pause or resume" );
      return;
    }
    if ( "job".equals( kind ) && !"stop".equals( action ) ) {
      badRequest( response, "only a transformation can be paused" );
      return;
    }
    Run run = finder.get().find( kind, carteId );
    if ( run == null ) {
      TrayCallGuard.reply( response, HttpServletResponse.SC_NOT_FOUND,
        TrayCallGuard.error( "not_found", "no such " + kind + " on this worker" ) );
      return;
    }
    boolean applied = apply( run, action );
    if ( applied ) {
      logBasic( "Tray asked this worker to " + action + " " + kind + " " + carteId );
    }
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put( "applied", applied );
    answer.put( "state", run.state() );
    TrayCallGuard.reply( response, HttpServletResponse.SC_OK, answer );
  }

  private static boolean apply( Run run, String action ) {
    String state = run.state();
    switch ( action ) {
      case "stop":
        if ( "running".equals( state ) || "paused".equals( state ) ) {
          run.stop();
          return true;
        }
        return false;
      case "pause":
        if ( "running".equals( state ) ) {
          run.pause();
          return true;
        }
        return false;
      default:
        if ( "paused".equals( state ) ) {
          run.resume();
          return true;
        }
        return false;
    }
  }

  static String state( Trans trans ) {
    if ( trans.isFinished() ) {
      return trans.getErrors() > 0 ? "failed" : trans.isStopped() ? "stopped" : "finished";
    }
    return trans.isStopped() ? "stopping" : trans.isPaused() ? "paused" : trans.isRunning() ? "running" : "waiting";
  }

  static String state( Job job ) {
    if ( job.isFinished() ) {
      return job.isStopped() ? "stopped" : job.getErrors() > 0 ? "failed" : "finished";
    }
    return !job.isActive() ? "waiting" : job.isStopped() ? "stopping" : "running";
  }

  private Run findInCarte( String kind, String carteId ) {
    if ( "trans".equals( kind ) ) {
      for ( CarteObjectEntry e : getTransformationMap().getTransformationObjects() ) {
        Trans trans = carteId.equals( e.getId() ) ? getTransformationMap().getTransformation( e ) : null;
        if ( trans != null ) {
          return new TransRun( trans );
        }
      }
      return null;
    }
    for ( CarteObjectEntry e : getJobMap().getJobObjects() ) {
      Job job = carteId.equals( e.getId() ) ? getJobMap().getJob( e ) : null;
      if ( job != null ) {
        return new JobRun( job );
      }
    }
    return null;
  }

  private record TransRun( Trans trans ) implements Run {
    @Override
    public String state() {
      return TrayControlServlet.state( trans );
    }

    @Override
    public void stop() {
      trans.stopAll();
    }

    @Override
    public void pause() {
      trans.pauseRunning();
    }

    @Override
    public void resume() {
      trans.resumeRunning();
    }
  }

  private record JobRun( Job job ) implements Run {
    @Override
    public String state() {
      return TrayControlServlet.state( job );
    }

    @Override
    public void stop() {
      job.stopAll();
    }

    @Override
    public void pause() {
      throw new UnsupportedOperationException( "a job can't be paused" );
    }

    @Override
    public void resume() {
      throw new UnsupportedOperationException( "a job can't be paused" );
    }
  }

  private static void badRequest( HttpServletResponse response, String message ) throws IOException {
    TrayCallGuard.reply( response, HttpServletResponse.SC_BAD_REQUEST,
      TrayCallGuard.error( "invalid_request", message ) );
  }

  @Override
  public String toString() {
    return "Tray control";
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
