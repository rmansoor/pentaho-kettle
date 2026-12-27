/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Wraps a Table input step's SQL with what a data service scan pushes down (CWDI-492, design 5.4):
 * {@code SELECT <columns> FROM (<the author's SQL>) hds_src WHERE <filters> <limit>}. The author's SQL is never edited
 * inside.
 *
 * <p>The values are typed values from the scan, written as SQL literals by this worker: Table input takes JDBC
 * parameters only from another step, so the worker writes them itself, with strict rules. A filter whose value
 * this class can't write safely for the database is left out, and the scan says so. Leaving filters out is always
 * safe, because the data services engine applies the whole query again to what the scan returns: an AND loses a term
 * (it keeps more rows), and an OR with a term left out is left out whole (it would keep fewer).
 *
 * <p>This follows the planner's push-down in helix-data-services (module pushdown, {@code TableInputSql}); a change
 * to the filter format there must change here too. The shared test cases are in this class's test.
 */
public final class SourceSql {

  /** How a database writes a row limit. */
  enum LimitStyle { LIMIT, FETCH_FIRST, TOP, NONE }

  /** What the worker needs to know of a database's SQL. */
  record Dialect( String name, String quoteOpen, String quoteClose, LimitStyle limit, boolean backslashEscapes,
                  boolean booleans, String dateFormat ) {

    String quote( String identifier ) {
      return quoteOpen + identifier.replace( quoteClose, quoteClose + quoteClose ) + quoteClose;
    }
  }

  static final Dialect ANSI = new Dialect( "ANSI", "\"", "\"", LimitStyle.NONE, false, false, "DATE '%s'" );

  /** The dialect for a Kettle database type (plugin id), for example {@code POSTGRESQL} or {@code MSSQLNATIVE}. */
  static Dialect dialect( String pluginId ) {
    String t = pluginId == null ? "" : pluginId.toUpperCase( Locale.ROOT );
    if ( t.contains( "POSTGRES" ) || t.contains( "REDSHIFT" ) || t.contains( "GREENPLUM" ) ) {
      return new Dialect( "PostgreSQL", "\"", "\"", LimitStyle.LIMIT, false, true, "DATE '%s'" );
    }
    if ( t.contains( "MYSQL" ) || t.contains( "MARIADB" ) ) {
      return new Dialect( "MySQL", "`", "`", LimitStyle.LIMIT, true, true, "DATE '%s'" );
    }
    if ( t.contains( "MSSQL" ) || t.contains( "SQLSERVER" ) ) {
      return new Dialect( "SQL Server", "[", "]", LimitStyle.TOP, false, false, "CAST('%s' AS DATE)" );
    }
    if ( t.contains( "ORACLE" ) ) {
      return new Dialect( "Oracle", "\"", "\"", LimitStyle.FETCH_FIRST, false, false, "DATE '%s'" );
    }
    if ( t.equals( "H2" ) || t.contains( "DUCKDB" ) || t.contains( "SNOWFLAKE" ) ) {
      return new Dialect( t, "\"", "\"", LimitStyle.LIMIT, false, true, "DATE '%s'" );
    }
    if ( t.contains( "DB2" ) ) {
      return new Dialect( "DB2", "\"", "\"", LimitStyle.FETCH_FIRST, false, true, "DATE '%s'" );
    }
    if ( t.contains( "CLICKHOUSE" ) ) {
      return new Dialect( "ClickHouse", "\"", "\"", LimitStyle.LIMIT, true, true, "toDate('%s')" );
    }
    return ANSI;
  }

  /**
   * The wrapped SQL.
   *
   * @param sql the author's SQL
   * @param variables true when the step replaces variables in its SQL: then a text value that could look like a
   *                  variable is left out
   * @param left the filters left out, with why, are added here
   */
  record Wrapped( String sql, boolean limitPushed, int filtersPushed ) {
  }

  static Wrapped wrap( String sql, Dialect d, JsonNode pushDown, boolean variables, List<String> left ) {
    String inner = sql.strip();
    while ( inner.endsWith( ";" ) ) {
      inner = inner.substring( 0, inner.length() - 1 ).strip();
    }
    JsonNode types = pushDown.path( "fieldTypes" );
    List<String> where = new ArrayList<>();
    for ( JsonNode f : pushDown.path( "filters" ) ) {
      String t = term( f, d, types, variables, left );
      if ( t != null ) {
        where.add( t );
      }
    }
    JsonNode limitNode = pushDown.path( "limit" );
    long limit = limitNode.canConvertToLong() && limitNode.longValue() > 0 ? limitNode.longValue() : 0;
    boolean pushLimit = limit > 0 && d.limit() != LimitStyle.NONE;
    if ( limit > 0 && !pushLimit ) {
      left.add( "the limit: " + d.name() + " has no row limit this worker writes" );
    }
    StringBuilder out = new StringBuilder( "SELECT " );
    if ( pushLimit && d.limit() == LimitStyle.TOP ) {
      out.append( "TOP " ).append( limit ).append( ' ' );
    }
    JsonNode columns = pushDown.path( "columns" );
    if ( !columns.isArray() ) {
      out.append( '*' );
    } else if ( columns.isEmpty() ) {
      out.append( "1 AS hds_one" );
    } else {
      for ( int i = 0; i < columns.size(); i++ ) {
        out.append( i > 0 ? ", " : "" ).append( d.quote( name( columns.get( i ) ) ) );
      }
    }
    out.append( " FROM (\n" ).append( inner ).append( "\n) hds_src" );
    if ( !where.isEmpty() ) {
      out.append( " WHERE " ).append( String.join( " AND ", where ) );
    }
    if ( pushLimit && d.limit() == LimitStyle.LIMIT ) {
      out.append( " LIMIT " ).append( limit );
    }
    if ( pushLimit && d.limit() == LimitStyle.FETCH_FIRST ) {
      out.append( " FETCH FIRST " ).append( limit ).append( " ROWS ONLY" );
    }
    return new Wrapped( out.toString(), pushLimit, where.size() );
  }

  private static final String NEVER = "1 = 0";

  /** One filter as SQL, or null when it is left out (then it is in {@code left}). */
  private static String term( JsonNode f, Dialect d, JsonNode types, boolean variables, List<String> left ) {
    String op = f.path( "op" ).asText( "" );
    if ( op.equals( "AND" ) || op.equals( "OR" ) ) {
      List<String> parts = new ArrayList<>();
      List<String> inner = new ArrayList<>();
      for ( JsonNode t : f.path( "terms" ) ) {
        String p = term( t, d, types, variables, inner );
        if ( p != null ) {
          parts.add( p );
        } else if ( op.equals( "OR" ) ) {
          left.add( "an OR filter, since one of its terms can't be written: " + String.join( "; ", inner ) );
          return null;
        }
      }
      left.addAll( inner );
      if ( parts.isEmpty() ) {
        return null;
      }
      return "(" + String.join( " " + op + " ", parts ) + ")";
    }
    String column = name( f.path( "column" ) );
    String c = d.quote( column );
    String type = types.path( column ).asText( "" );
    JsonNode values = f.path( "values" );
    try {
      switch ( op ) {
        case "IS_NULL":
          return c + " IS NULL";
        case "IS_NOT_NULL":
          return c + " IS NOT NULL";
        case "IN": {
          List<String> lits = new ArrayList<>();
          for ( JsonNode v : values ) {
            if ( !v.isNull() ) { // x IN (NULL) is never true
              lits.add( literal( v, type, d, variables ) );
            }
          }
          return lits.isEmpty() ? NEVER : c + " IN (" + String.join( ", ", lits ) + ")";
        }
        case "LIKE_PREFIX": {
          JsonNode v = values.path( 0 );
          if ( !v.isTextual() ) {
            throw new Unwritable( "a prefix that isn't text" );
          }
          String p = v.asText().replace( "!", "!!" ).replace( "%", "!%" ).replace( "_", "!_" ) + "%";
          return c + " LIKE " + text( p, d, variables ) + " ESCAPE '!'";
        }
        case "EQ":
        case "NE":
        case "LT":
        case "LE":
        case "GT":
        case "GE": {
          JsonNode v = values.path( 0 );
          if ( v.isNull() || v.isMissingNode() ) {
            return NEVER; // a comparison with NULL is never true
          }
          String sqlOp = switch ( op ) {
            case "EQ" -> "=";
            case "NE" -> "<>";
            case "LT" -> "<";
            case "LE" -> "<=";
            case "GT" -> ">";
            default -> ">=";
          };
          return c + " " + sqlOp + " " + literal( v, type, d, variables );
        }
        default:
          throw new Unwritable( "an operator this worker doesn't know" );
      }
    } catch ( Unwritable e ) {
      left.add( "a filter on " + column + ": " + e.getMessage() );
      return null;
    }
  }

  private static String literal( JsonNode v, String type, Dialect d, boolean variables ) throws Unwritable {
    if ( type.equals( "DATE" ) && v.isIntegralNumber() ) {
      long days = v.longValue();
      if ( days < -719_162 || days > 2_932_896 ) { // years 1 to 9999
        throw new Unwritable( "a date out of range" );
      }
      return String.format( Locale.ROOT, d.dateFormat(), LocalDate.ofEpochDay( days ) );
    }
    if ( v.isTextual() ) {
      return text( v.asText(), d, variables );
    }
    if ( v.isIntegralNumber() || v.isFloatingPointNumber() ) {
      BigDecimal b = v.decimalValue();
      return b.toPlainString();
    }
    if ( v.isBoolean() ) {
      if ( !d.booleans() ) {
        throw new Unwritable( d.name() + " has no boolean literals" );
      }
      return v.booleanValue() ? "TRUE" : "FALSE";
    }
    throw new Unwritable( "a value of a kind this worker doesn't write" );
  }

  private static String text( String s, Dialect d, boolean variables ) throws Unwritable {
    for ( int i = 0; i < s.length(); i++ ) {
      if ( s.charAt( i ) < 0x20 || s.charAt( i ) == 0x7f ) {
        throw new Unwritable( "a text with control characters" );
      }
    }
    if ( variables && ( s.contains( "$" ) || s.contains( "%%" ) ) ) {
      throw new Unwritable( "a text that looks like a variable, and the step replaces variables" );
    }
    String q = s.replace( "'", "''" );
    if ( d.backslashEscapes() ) {
      q = q.replace( "\\", "\\\\" );
    }
    return "'" + q + "'";
  }

  private static String name( JsonNode n ) {
    if ( !n.isTextual() || n.asText().isEmpty() || n.asText().length() > 255 ) {
      throw new IllegalArgumentException( "pushDown names a field that isn't a name" );
    }
    return n.asText();
  }

  private static final class Unwritable extends Exception {
    private static final long serialVersionUID = 1L;

    Unwritable( String message ) {
      super( message, null, false, false );
    }
  }
}
