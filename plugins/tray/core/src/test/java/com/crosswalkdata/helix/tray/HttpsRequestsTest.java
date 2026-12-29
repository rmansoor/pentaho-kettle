/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.tray;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** CWDI-530: a worker behind a TLS proxy on its own machine is reached over https. */
public class HttpsRequestsTest {

  private static final String HTTPS = "https://10.0.0.4";

  private static HttpServletRequest call( boolean secure, String from, String forwardedProto ) {
    HttpServletRequest request = mock( HttpServletRequest.class );
    when( request.isSecure() ).thenReturn( secure );
    when( request.getRemoteAddr() ).thenReturn( from );
    when( request.getHeader( HttpsRequests.FORWARDED_PROTO ) ).thenReturn( forwardedProto );
    return request;
  }

  @Test
  public void httpsToCarteItselfIsHttps() {
    assertTrue( HttpsRequests.isHttps( call( true, "203.0.113.9", null ), null ) );
  }

  @Test
  public void aProxyOnThisMachineThatSaysHttpsIsHttps() {
    assertTrue( HttpsRequests.isHttps( call( false, "127.0.0.1", "https" ), HTTPS ) );
    assertTrue( HttpsRequests.isHttps( call( false, "0:0:0:0:0:0:0:1", "HTTPS" ), HTTPS ) );
    assertTrue( HttpsRequests.isHttps( call( false, "::1", "https" ), HTTPS.toUpperCase() ) );
    assertTrue( "the proxy's own value is the last", HttpsRequests.isHttps( call( false, "127.0.0.1", "http, https" ), HTTPS ) );
  }

  @Test
  public void plainHttpOnTheNetworkIsStillRefused() {
    // a client elsewhere can send the header itself: only the machine's own proxy is believed
    assertFalse( HttpsRequests.isHttps( call( false, "203.0.113.9", "https" ), HTTPS ) );
    assertFalse( HttpsRequests.isHttps( call( false, "10.0.0.4", "https" ), HTTPS ) );
  }

  @Test
  public void theProxyMustSayHttps() {
    assertFalse( HttpsRequests.isHttps( call( false, "127.0.0.1", null ), HTTPS ) );
    assertFalse( HttpsRequests.isHttps( call( false, "127.0.0.1", "http" ), HTTPS ) );
    assertFalse( "the client's value doesn't count", HttpsRequests.isHttps( call( false, "127.0.0.1", "https, http" ), HTTPS ) );
  }

  @Test
  public void aWorkerAdvertisedOverHttpIsNotHttps() {
    assertFalse( HttpsRequests.isHttps( call( false, "127.0.0.1", "https" ), "http://10.0.0.4:8081" ) );
    assertFalse( HttpsRequests.isHttps( call( false, "127.0.0.1", "https" ), null ) );
  }

  @Test
  public void onlyAddressLiteralsAreLoopback() {
    assertFalse( HttpsRequests.isLoopback( "localhost" ) );
    assertFalse( HttpsRequests.isLoopback( null ) );
    assertTrue( HttpsRequests.isLoopback( "127.0.0.2" ) );
    assertTrue( HttpsRequests.isLoopback( "[::1]" ) );
  }
}
