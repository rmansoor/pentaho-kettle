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

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Tray's signature on its calls to this worker (CWDI-217), so Tray needs no Carte account.
 * <p>
 * The key comes from the worker's own secret (CWDI-182). Tray stores only the secret's SHA-256 hash, and the worker can
 * compute that hash, so both sides derive the same key: {@code HMAC-SHA256(key = hex(SHA-256(secret)), "tray-dispatch-v1")}.
 * Tray sends
 * <pre>X-Tray-Signature: v1 t=&lt;unix seconds&gt;,n=&lt;nonce&gt;,s=&lt;base64url HMAC-SHA256&gt;</pre>
 * over {@code "v1\n" + METHOD + "\n" + path?query + "\n" + t + "\n" + n + "\n" + hex(SHA-256(body))}. A signature is
 * good for {@link #WINDOW_SECONDS} either side of now, and each nonce is accepted once.
 */
public final class TraySignature {

  public static final String HEADER = "X-Tray-Signature";
  /** Advertised in the registration so Tray knows it can sign calls to this worker. */
  public static final String CAPABILITY = "signed-dispatch";
  public static final long WINDOW_SECONDS = 60;
  private static final Pattern FORMAT =
    Pattern.compile( "^v1 t=(\\d{1,12}),n=([A-Za-z0-9_-]{16,64}),s=([A-Za-z0-9_-]{43})$" );
  private static final int MAX_NONCES = 10_000;

  /** Nonces seen inside the window, oldest first: a replayed request is refused. */
  private final Map<String, Long> seen = new LinkedHashMap<>();

  /** The signing key from the worker's secret. */
  public static byte[] key( String workerSecret ) {
    String secretHash = HexFormat.of().formatHex( sha256( workerSecret.getBytes( StandardCharsets.UTF_8 ) ) );
    return hmac( secretHash.getBytes( StandardCharsets.US_ASCII ), "tray-dispatch-v1".getBytes( StandardCharsets.US_ASCII ) );
  }

  /** The header value Tray would send; used by the tests to sign like Tray. */
  public static String sign( byte[] key, String method, String pathAndQuery, long t, String nonce, byte[] body ) {
    return "v1 t=" + t + ",n=" + nonce + ",s="
      + Base64.getUrlEncoder().withoutPadding().encodeToString( hmac( key, payload( method, pathAndQuery, t, nonce, body ) ) );
  }

  /**
   * Null when the header is a good, fresh signature of this request by the holder of {@code workerSecret}; otherwise
   * why not, for the 401 answer. Never says which part of a well-formed signature was wrong.
   */
  public String verify( String header, String workerSecret, String method, String pathAndQuery, byte[] body,
                        long nowSeconds ) {
    if ( header == null || header.isEmpty() ) {
      return "this call must carry Tray's " + HEADER + " header";
    }
    if ( workerSecret == null ) {
      return "this worker has no Tray secret yet, so it can't check Tray's signature";
    }
    Matcher m = FORMAT.matcher( header.trim() );
    if ( !m.matches() ) {
      return "the " + HEADER + " header is malformed";
    }
    long t = Long.parseLong( m.group( 1 ) );
    if ( Math.abs( nowSeconds - t ) > WINDOW_SECONDS ) {
      return "the signature is outside the " + WINDOW_SECONDS + " s window (check both clocks)";
    }
    byte[] expected = hmac( key( workerSecret ), payload( method, pathAndQuery, t, m.group( 2 ), body ) );
    byte[] presented = Base64.getUrlDecoder().decode( m.group( 3 ) );
    if ( !MessageDigest.isEqual( expected, presented ) ) {
      return "the signature doesn't match";
    }
    synchronized ( seen ) {
      for ( Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator(); it.hasNext(); ) {
        Map.Entry<String, Long> e = it.next();
        if ( e.getValue() < nowSeconds - 2 * WINDOW_SECONDS || seen.size() > MAX_NONCES ) {
          it.remove();
        } else {
          break;
        }
      }
      if ( seen.putIfAbsent( m.group( 2 ), nowSeconds ) != null ) {
        return "this signed request was already used";
      }
    }
    return null;
  }

  private static byte[] payload( String method, String pathAndQuery, long t, String nonce, byte[] body ) {
    return ( "v1\n" + method.toUpperCase() + "\n" + pathAndQuery + "\n" + t + "\n" + nonce + "\n"
      + HexFormat.of().formatHex( sha256( body == null ? new byte[0] : body ) ) ).getBytes( StandardCharsets.UTF_8 );
  }

  private static byte[] sha256( byte[] data ) {
    try {
      return MessageDigest.getInstance( "SHA-256" ).digest( data );
    } catch ( NoSuchAlgorithmException e ) {
      throw new IllegalStateException( e );
    }
  }

  private static byte[] hmac( byte[] key, byte[] data ) {
    try {
      Mac mac = Mac.getInstance( "HmacSHA256" );
      mac.init( new SecretKeySpec( key, "HmacSHA256" ) );
      return mac.doFinal( data );
    } catch ( NoSuchAlgorithmException | InvalidKeyException e ) {
      throw new IllegalStateException( e );
    }
  }
}
