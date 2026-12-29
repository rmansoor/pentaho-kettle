/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.tray;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a call to the worker came over https (CWDI-530).
 *
 * <p>A worker is often reached through a TLS proxy on its own machine, for example Caddy on port 443 in front of Carte
 * on {@code 127.0.0.1:8081}. Carte then sees plain http from the proxy, although the network path is https. Such a call
 * counts as https when all three hold:
 * <ul>
 *   <li>the worker's advertised address is https, so Tray is told to come over https;</li>
 *   <li>the call comes from this machine (a loopback address), where the proxy runs;</li>
 *   <li>the proxy says the client came over https: the last value of {@code X-Forwarded-Proto} is {@code https}.</li>
 * </ul>
 * A call from anywhere else must itself be https, whatever its headers say, so plain http on the network is still
 * refused unless the worker allows it ({@code log_allow_http}). A proxy on another machine needs Carte's own SSL
 * settings instead.
 */
public final class HttpsRequests {

  public static final String FORWARDED_PROTO = "X-Forwarded-Proto";

  /** An address literal, so that checking it never asks DNS. */
  private static final Pattern ADDRESS = Pattern.compile( "^[0-9A-Fa-f:.\\[\\]%]+$" );

  private HttpsRequests() {
  }

  /**
   * @param advertisedUrl the address this worker gives Tray, or null when it isn't known
   */
  public static boolean isHttps( HttpServletRequest request, String advertisedUrl ) {
    if ( request.isSecure() ) {
      return true;
    }
    return advertisedUrl != null && advertisedUrl.toLowerCase( Locale.ROOT ).startsWith( "https://" )
      && "https".equalsIgnoreCase( lastForwardedProto( request ) ) && isLoopback( request.getRemoteAddr() );
  }

  /** A proxy appends what it saw, so the last value is the one set by the proxy in front of Carte. */
  static String lastForwardedProto( HttpServletRequest request ) {
    String value = request.getHeader( FORWARDED_PROTO );
    if ( value == null ) {
      return null;
    }
    int comma = value.lastIndexOf( ',' );
    return ( comma < 0 ? value : value.substring( comma + 1 ) ).trim();
  }

  static boolean isLoopback( String address ) {
    if ( address == null || !ADDRESS.matcher( address ).matches() ) {
      return false;
    }
    try {
      String literal = address.startsWith( "[" ) && address.endsWith( "]" ) ? address.substring( 1, address.length() - 1 )
        : address;
      return InetAddress.getByName( literal ).isLoopbackAddress();
    } catch ( UnknownHostException | RuntimeException e ) {
      return false;
    }
  }
}
