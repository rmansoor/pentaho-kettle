/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A data service scan, as Tray sends it to {@code trayRows} (CWDI-492, design 6.5): the published service, the
 * pipeline version it pins, the columns with their declared SQL types, what to push down to the source, and a limit.
 */
public final class ScanSpec {

  /** The declared SQL types a column may have; the Arrow type the worker sends follows from it. */
  public enum Type {
    VARCHAR, BIGINT, INTEGER, SMALLINT, DOUBLE, DECIMAL, DATE, TIME, TIMESTAMP, TIMESTAMP_WITH_TIME_ZONE, BOOLEAN,
    VARBINARY
  }

  /** One service column. */
  public record Column( String name, Type type, Integer precision, Integer scale, boolean nullable ) {
  }

  public final String service;
  public final String version;
  public final List<Column> columns;
  /** What the planner asks the source step for; null for nothing. */
  public final JsonNode pushDown;
  /** The most rows the query needs, or 0 for all. */
  public final long limit;

  private ScanSpec( String service, String version, List<Column> columns, JsonNode pushDown, long limit ) {
    this.service = service;
    this.version = version;
    this.columns = Collections.unmodifiableList( columns );
    this.pushDown = pushDown;
    this.limit = limit;
  }

  /** @throws IllegalArgumentException with a message for the caller when the scan isn't valid */
  public static ScanSpec parse( JsonNode scan ) {
    if ( scan == null || !scan.isObject() ) {
      throw new IllegalArgumentException( "scan must be an object" );
    }
    String service = text( scan, "service", 511 );
    String version = text( scan, "version", 255 );
    JsonNode cols = scan.path( "columns" );
    if ( !cols.isArray() || cols.isEmpty() || cols.size() > 1000 ) {
      throw new IllegalArgumentException( "scan.columns must list 1 to 1000 columns" );
    }
    List<Column> columns = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for ( JsonNode c : cols ) {
      String name = text( c, "name", 255 );
      if ( !names.add( name ) ) {
        throw new IllegalArgumentException( "scan.columns names " + name + " twice" );
      }
      Type type;
      try {
        type = Type.valueOf( text( c, "type", 32 ) );
      } catch ( IllegalArgumentException e ) {
        throw new IllegalArgumentException( "scan.columns: " + name + " has a type this worker doesn't know" );
      }
      columns.add( new Column( name, type, number( c, "precision" ), number( c, "scale" ),
        !c.has( "nullable" ) || c.path( "nullable" ).asBoolean( true ) ) );
    }
    JsonNode pushDown = scan.path( "pushDown" );
    if ( !pushDown.isMissingNode() && !pushDown.isNull() && !pushDown.isObject() ) {
      throw new IllegalArgumentException( "scan.pushDown must be an object" );
    }
    JsonNode limit = scan.path( "limit" );
    if ( !limit.isMissingNode() && !limit.isNull() && ( !limit.canConvertToLong() || limit.longValue() < 1 ) ) {
      throw new IllegalArgumentException( "scan.limit must be a whole number from 1" );
    }
    return new ScanSpec( service, version, columns,
      pushDown.isObject() ? pushDown : null, limit.isIntegralNumber() ? limit.longValue() : 0 );
  }

  private static String text( JsonNode n, String field, int max ) {
    JsonNode v = n.path( field );
    if ( !v.isTextual() || v.asText().isBlank() || v.asText().length() > max ) {
      throw new IllegalArgumentException( "scan: " + field + " is required (at most " + max + " characters)" );
    }
    return v.asText();
  }

  private static Integer number( JsonNode n, String field ) {
    JsonNode v = n.path( field );
    if ( v.isMissingNode() || v.isNull() ) {
      return null;
    }
    if ( !v.isIntegralNumber() || v.intValue() < 0 || v.intValue() > 1000 ) {
      throw new IllegalArgumentException( "scan.columns: " + field + " must be a whole number from 0 to 1000" );
    }
    return v.intValue();
  }
}
