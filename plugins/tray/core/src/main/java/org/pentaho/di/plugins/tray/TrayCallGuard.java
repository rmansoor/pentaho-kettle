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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * What every Tray call to this worker goes through (CWDI-217): POST only, a body of at most 1 MiB, and Tray's
 * signature. The Tray paths are left out of Carte's own basic auth (WebServer), so the signature is the only check:
 * an unsigned call is refused even when it carries a valid Carte login.
 */
final class TrayCallGuard {

  static final int MAX_BODY = 1024 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper();
  /** One replay cache for all Tray servlets on this worker. */
  static final TraySignature SIGNATURES = new TraySignature();

  /** This worker's current secret, from the running registration; null before it has one. */
  static final Supplier<String> RUNNING_SECRET = () -> {
    TrayRegistrationService running = TrayCarte.running();
    return running == null ? null : running.secret();
  };

  static final LongSupplier SYSTEM_CLOCK = () -> System.currentTimeMillis() / 1000;

  private TrayCallGuard() {
  }

  /**
   * The request body when the call is a POST signed by Tray; otherwise answers the call (405, 400 or 401) and returns
   * null.
   */
  static byte[] accept( HttpServletRequest request, HttpServletResponse response, TraySignature signatures,
                        Supplier<String> secret, LongSupplier clock ) throws IOException {
    if ( !"POST".equalsIgnoreCase( request.getMethod() ) ) {
      response.setHeader( "Allow", "POST" );
      reply( response, HttpServletResponse.SC_METHOD_NOT_ALLOWED, error( "method_not_allowed", "use POST" ) );
      return null;
    }
    if ( request.getContentLength() > MAX_BODY ) {
      reply( response, HttpServletResponse.SC_BAD_REQUEST, error( "invalid_request", "the body is larger than 1 MiB" ) );
      return null;
    }
    byte[] body = read( request.getInputStream() );
    if ( body == null ) {
      reply( response, HttpServletResponse.SC_BAD_REQUEST, error( "invalid_request", "the body is larger than 1 MiB" ) );
      return null;
    }
    String query = request.getQueryString();
    String why = signatures.verify( request.getHeader( TraySignature.HEADER ), secret.get(), request.getMethod(),
      request.getRequestURI() + ( query == null ? "" : "?" + query ), body, clock.getAsLong() );
    if ( why != null ) {
      reply( response, HttpServletResponse.SC_UNAUTHORIZED, error( "unauthorized", why ) );
      return null;
    }
    return body;
  }

  private static byte[] read( InputStream in ) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[8192];
    for ( int n; ( n = in.read( buf ) ) != -1; ) {
      out.write( buf, 0, n );
      if ( out.size() > MAX_BODY ) {
        return null;
      }
    }
    return out.toByteArray();
  }

  static Map<String, Object> error( String code, String message ) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put( "error", code );
    m.put( "message", message );
    return m;
  }

  static void reply( HttpServletResponse response, int status, Map<String, Object> body ) throws IOException {
    response.setStatus( status );
    response.setContentType( "application/json" );
    response.setCharacterEncoding( "UTF-8" );
    response.getWriter().write( JSON.writeValueAsString( body ) );
    response.getWriter().flush();
  }
}
