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

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What Tray asks this Carte to run: the body of {@code POST /kettle/trayRun}. Values travel in the body, never in the
 * URL, because parameters can hold credentials.
 */
public final class TrayRunRequest {

  static final Pattern NAME = Pattern.compile( "^[A-Za-z_][A-Za-z0-9_.-]{0,127}$" );
  static final int MAX_NAMED_VALUES = 100;
  static final int MAX_VALUE = 4096;
  static final int MAX_PATH = 1024;

  public enum Kind { JOB, TRANS }

  final String trayJobId;
  final Kind kind;
  final boolean repository;
  final String path;
  final String repositoryName;
  final Map<String, String> parameters;
  final Map<String, String> variables;
  final String logLevel;
  /** The run's own memory limit in MB, from Tray (CWDI-444); 0 for none. */
  int memoryLimitMb;

  private TrayRunRequest( String trayJobId, Kind kind, boolean repository, String path, String repositoryName,
                          Map<String, String> parameters, Map<String, String> variables, String logLevel ) {
    this.trayJobId = trayJobId;
    this.kind = kind;
    this.repository = repository;
    this.path = path;
    this.repositoryName = repositoryName;
    this.parameters = parameters;
    this.variables = variables;
    this.logLevel = logLevel;
  }

  /**
   * <pre>{"trayJobId": uuid, "kind": "job"|"trans", "source": {"type": "file"|"repository", "path": ..., "repository": ...},
   *  "parameters": {..}, "variables": {..}, "logLevel": "Basic"}</pre>
   *
   * @throws IllegalArgumentException with a message fit to return to Tray
   */
  public static TrayRunRequest parse( JsonNode body ) {
    TrayRunRequest r = parseRun( body );
    JsonNode limit = body.get( "memoryLimitMb" );
    if ( limit != null && !limit.isNull() ) {
      if ( !limit.isIntegralNumber() || !limit.canConvertToInt() || limit.asInt() < 0 ) {
        throw new IllegalArgumentException( "memoryLimitMb must be a whole number of MB from 0" );
      }
      r.memoryLimitMb = limit.asInt();
    }
    return r;
  }

  private static TrayRunRequest parseRun( JsonNode body ) {
    if ( body == null || !body.isObject() ) {
      throw new IllegalArgumentException( "the body must be a JSON object" );
    }
    String trayJobId = text( body, "trayJobId", true );
    try {
      if ( !UUID.fromString( trayJobId ).toString().equalsIgnoreCase( trayJobId ) ) {
        throw new IllegalArgumentException();
      }
    } catch ( IllegalArgumentException e ) {
      throw new IllegalArgumentException( "trayJobId must be a UUID" );
    }
    String kindText = text( body, "kind", true );
    Kind kind;
    if ( "job".equals( kindText ) ) {
      kind = Kind.JOB;
    } else if ( "trans".equals( kindText ) ) {
      kind = Kind.TRANS;
    } else {
      throw new IllegalArgumentException( "kind must be job or trans" );
    }
    JsonNode source = body.get( "source" );
    if ( source == null || !source.isObject() ) {
      throw new IllegalArgumentException( "source is required" );
    }
    String type = text( source, "type", true );
    if ( !"file".equals( type ) && !"repository".equals( type ) ) {
      throw new IllegalArgumentException( "source.type must be file or repository" );
    }
    String path = text( source, "path", true );
    if ( path.length() > MAX_PATH ) {
      throw new IllegalArgumentException( "source.path is longer than " + MAX_PATH + " characters" );
    }
    String repositoryName = text( source, "repository", false );
    return new TrayRunRequest( trayJobId.toLowerCase(), kind, "repository".equals( type ), path, repositoryName,
      namedValues( body, "parameters" ), namedValues( body, "variables" ), text( body, "logLevel", false ) );
  }

  private static String text( JsonNode node, String field, boolean required ) {
    JsonNode v = node.get( field );
    if ( v == null || v.isNull() ) {
      if ( required ) {
        throw new IllegalArgumentException( field + " is required" );
      }
      return null;
    }
    if ( !v.isTextual() || ( required && v.asText().trim().isEmpty() ) ) {
      throw new IllegalArgumentException( field + " must be a non-empty string" );
    }
    return v.asText();
  }

  private static Map<String, String> namedValues( JsonNode body, String field ) {
    JsonNode node = body.get( field );
    if ( node == null || node.isNull() ) {
      return Collections.emptyMap();
    }
    if ( !node.isObject() ) {
      throw new IllegalArgumentException( field + " must be an object" );
    }
    if ( node.size() > MAX_NAMED_VALUES ) {
      throw new IllegalArgumentException( field + " has more than " + MAX_NAMED_VALUES + " entries" );
    }
    Map<String, String> values = new LinkedHashMap<>();
    for ( Iterator<Map.Entry<String, JsonNode>> it = node.fields(); it.hasNext(); ) {
      Map.Entry<String, JsonNode> e = it.next();
      if ( !NAME.matcher( e.getKey() ).matches() ) {
        throw new IllegalArgumentException( field + " has an invalid name: '" + e.getKey() + "'" );
      }
      if ( !e.getValue().isTextual() ) {
        throw new IllegalArgumentException( field + "." + e.getKey() + " must be a string" );
      }
      if ( e.getValue().asText().length() > MAX_VALUE ) {
        throw new IllegalArgumentException( field + "." + e.getKey() + " is longer than " + MAX_VALUE + " characters" );
      }
      values.put( e.getKey(), e.getValue().asText() );
    }
    return values;
  }
}
