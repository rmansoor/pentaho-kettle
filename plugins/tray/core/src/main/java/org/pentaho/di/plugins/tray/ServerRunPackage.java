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
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.EncryptionMethod;
import com.nimbusds.jose.JWEAlgorithm;
import com.nimbusds.jose.JWEHeader;
import com.nimbusds.jose.JWEObject;
import com.nimbusds.jose.crypto.ECDHDecrypter;

/**
 * Everything a run of the Pentaho Server needs that isn't on this worker, encrypted for this worker only. It holds
 * passwords: it stays in memory, and no message about it quotes it.
 *
 * @param token     for this worker's calls to the server about this run
 * @param main      the path of the pipeline that runs, a key of {@code pipelines}
 * @param pipelines path to XML: the main pipeline and those it calls
 * @param mask      texts that must never be written or sent: this worker replaces them with {@code ***}
 */
@JsonIgnoreProperties( ignoreUnknown = true )
record ServerRunPackage( int version, String runId, int attempt, String workerId, String token, long tokenEnds,
                         String server, String kind, String name, String main, Map<String, String> pipelines,
                         List<String> connections, Map<String, String> parameters, Map<String, String> variables,
                         String logLevel, Preview preview, Map<String, Long> limits, List<String> mask ) {

  static final int VERSION = 1;
  static final int MAX_BYTES = 5 * 1024 * 1024;
  /** As sent it is base64, a third longer, plus its header. */
  static final int MAX_SEALED = MAX_BYTES / 3 * 4 + 64 * 1024;
  private static final ObjectMapper JSON = new ObjectMapper();

  @JsonIgnoreProperties( ignoreUnknown = true )
  record Preview( String step, int rows ) {
  }

  /** A package this worker doesn't use; the message is fit for a log. */
  static final class Refused extends Exception {
    private static final long serialVersionUID = 1L;

    Refused( String message ) {
      super( message );
    }
  }

  /** Opens and checks the package for one attempt of a run; anything that isn't exactly as agreed is refused. */
  static ServerRunPackage open( String sealed, WorkerRunKeys keys, TrayRunRequest asked, String workerId,
                                List<String> servers ) throws Refused {
    if ( sealed == null || sealed.length() > MAX_SEALED ) {
      throw new Refused( "the answer is larger than a run's package can be" );
    }
    ServerRunPackage p;
    JWEHeader header;
    try {
      JWEObject jwe = JWEObject.parse( sealed.trim() );
      header = jwe.getHeader();
      // Compression would let a small answer grow without limit.
      if ( !JWEAlgorithm.ECDH_ES.equals( header.getAlgorithm() )
        || !EncryptionMethod.A256GCM.equals( header.getEncryptionMethod() ) || header.getCompressionAlgorithm() != null
        || !keys.encryptionKeyId().equals( header.getKeyID() ) ) {
        throw new Refused( "the package isn't encrypted for this worker the agreed way" );
      }
      jwe.decrypt( new ECDHDecrypter( keys.encryptionKey() ) );
      byte[] content = jwe.getPayload().toBytes();
      if ( content.length > MAX_BYTES ) {
        throw new Refused( "the package is too large" );
      }
      p = JSON.readValue( content, ServerRunPackage.class );
    } catch ( Refused e ) {
      throw e;
    } catch ( IOException | java.text.ParseException | com.nimbusds.jose.JOSEException | RuntimeException e ) {
      // Without the cause: a parser's message can quote the content.
      throw new Refused( "the package can't be opened" );
    }
    if ( p == null || p.version != VERSION ) {
      throw new Refused( "the package has a version this worker doesn't know" );
    }
    if ( !asked.runId.equals( p.runId ) || asked.attempt != p.attempt || !workerId.equals( p.workerId )
      || !asked.runId.equals( header.getCustomParam( "run" ) )
      || !( header.getCustomParam( "attempt" ) instanceof Number n && n.longValue() == asked.attempt ) ) {
      throw new Refused( "the package is for another run, attempt or worker" );
    }
    if ( !( asked.kind == TrayRunRequest.Kind.JOB ? "job" : "transformation" ).equals( p.kind ) ) {
      throw new Refused( "the package is of another kind than Tray said" );
    }
    if ( p.server == null || !servers.contains( p.server.replaceAll( "/+$", "" ) ) ) {
      throw new Refused( "the package names a server this worker isn't set up for" );
    }
    if ( p.token == null || p.token.isEmpty() || p.main == null || p.pipelines == null
      || p.pipelines.get( p.main ) == null ) {
      throw new Refused( "the package isn't complete" );
    }
    return p;
  }

  Map<String, String> parametersOrNone() {
    return parameters == null ? Map.of() : parameters;
  }

  Map<String, String> variablesOrNone() {
    return variables == null ? Map.of() : variables;
  }

  /** Never the token, connections or values. */
  @Override
  public String toString() {
    return "ServerRunPackage[" + runId + " attempt " + attempt + "]";
  }
}
