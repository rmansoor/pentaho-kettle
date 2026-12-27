/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** The SQL a scan's push-down wraps around a Table input's own SQL (CWDI-492). */
public class SourceSqlTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private final List<String> left = new ArrayList<>();

  private static JsonNode pushDown( String filters, String more ) throws Exception {
    return JSON.readTree( "{\"step\":\"orders\",\"kind\":\"TABLE_INPUT\",\"columns\":[\"id\",\"region\"],"
      + "\"filters\":" + filters + ",\"fieldTypes\":{\"day\":\"DATE\",\"region\":\"VARCHAR\"}"
      + ( more == null ? "" : "," + more ) + "}" );
  }

  private String wrap( String db, String filters, String more, boolean variables ) throws Exception {
    return SourceSql.wrap( "SELECT * FROM orders o;", SourceSql.dialect( db ), pushDown( filters, more ), variables,
      left ).sql();
  }

  @Test
  public void columnsFiltersAndTheLimitWrapTheAuthorsSql() throws Exception {
    assertEquals( "SELECT \"id\", \"region\" FROM (\nSELECT * FROM orders o\n) hds_src WHERE \"region\" = 'eu' "
        + "AND \"day\" >= DATE '2026-01-01' AND \"amount\" IN (1, 2.5) LIMIT 10",
      wrap( "POSTGRESQL", "[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"eu\"]},"
        + "{\"column\":\"day\",\"op\":\"GE\",\"values\":[20454]},"
        + "{\"column\":\"amount\",\"op\":\"IN\",\"values\":[1,null,2.5]}]", "\"limit\":10", false ) );
    assertTrue( left.isEmpty() );
  }

  @Test
  public void eachDatabaseGetsItsOwnQuotesDatesAndLimit() throws Exception {
    String f = "[{\"column\":\"day\",\"op\":\"LT\",\"values\":[20454]}]";
    assertEquals( "SELECT TOP 5 [id], [region] FROM (\nSELECT * FROM orders o\n) hds_src WHERE [day] < "
      + "CAST('2026-01-01' AS DATE)", wrap( "MSSQLNATIVE", f, "\"limit\":5", false ) );
    assertEquals( "SELECT `id`, `region` FROM (\nSELECT * FROM orders o\n) hds_src WHERE `day` < DATE '2026-01-01' "
      + "LIMIT 5", wrap( "MYSQL", f, "\"limit\":5", false ) );
    assertEquals( "SELECT \"id\", \"region\" FROM (\nSELECT * FROM orders o\n) hds_src WHERE \"day\" < "
      + "DATE '2026-01-01' FETCH FIRST 5 ROWS ONLY", wrap( "ORACLE", f, "\"limit\":5", false ) );
    left.clear();
    assertTrue( wrap( "GENERIC", f, "\"limit\":5", false ).endsWith( "WHERE \"day\" < DATE '2026-01-01'" ) );
    assertEquals( List.of( "the limit: ANSI has no row limit this worker writes" ), left );
  }

  /** Values are literals the worker writes itself, so nothing in a value can end the literal. */
  @Test
  public void aValueCannotEndItsLiteral() throws Exception {
    String sql = wrap( "POSTGRESQL", "[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"eu' OR '1'='1\"]}]", null,
      false );
    assertTrue( sql, sql.endsWith( "WHERE \"region\" = 'eu'' OR ''1''=''1'" ) );
    // MySQL and ClickHouse read backslashes in literals
    sql = wrap( "MYSQL", "[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"a\\\\' OR 1=1 -- \"]}]", null, false );
    assertTrue( sql, sql.endsWith( "WHERE `region` = 'a\\\\'' OR 1=1 -- '" ) );
    // a name can't end its quotes either
    sql = wrap( "POSTGRESQL", "[{\"column\":\"x\\\" OR 1=1 --\",\"op\":\"IS_NULL\",\"values\":[]}]", null, false );
    assertTrue( sql, sql.endsWith( "WHERE \"x\"\" OR 1=1 --\" IS NULL" ) );
    assertTrue( left.isEmpty() );
  }

  @Test
  public void whatCantBeWrittenSafelyIsLeftOutAndSaid() throws Exception {
    String sql = wrap( "POSTGRESQL", "[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"line\\nbreak\"]},"
      + "{\"column\":\"region\",\"op\":\"NE\",\"values\":[\"${SECRET}\"]},"
      + "{\"column\":\"id\",\"op\":\"GT\",\"values\":[3]}]", null, true );
    assertTrue( sql, sql.endsWith( "WHERE \"id\" > 3" ) );
    assertEquals( 2, left.size() );
    assertTrue( left.get( 0 ), left.get( 0 ).contains( "control characters" ) );
    assertTrue( left.get( 1 ), left.get( 1 ).contains( "variable" ) );
  }

  /** Leaving out a term of an AND keeps more rows (safe); of an OR it would keep fewer, so the OR goes whole. */
  @Test
  public void anOrWithATermLeftOutIsLeftOutWhole() throws Exception {
    String sql = wrap( "SQLSERVER", "[{\"op\":\"OR\",\"terms\":[{\"column\":\"id\",\"op\":\"EQ\",\"values\":[1]},"
      + "{\"column\":\"flag\",\"op\":\"EQ\",\"values\":[true]}]},"
      + "{\"op\":\"AND\",\"terms\":[{\"column\":\"id\",\"op\":\"LT\",\"values\":[9]},"
      + "{\"column\":\"flag\",\"op\":\"EQ\",\"values\":[false]}]}]", null, false );
    assertTrue( sql, sql.endsWith( "WHERE ([id] < 9)" ) );
    assertEquals( 2, left.size() );
    assertTrue( left.get( 0 ), left.get( 0 ).startsWith( "an OR filter" ) );
  }

  @Test
  public void nullsInAndLikePrefixes() throws Exception {
    String sql = wrap( "H2", "[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[null]},"
      + "{\"column\":\"region\",\"op\":\"IN\",\"values\":[null]},"
      + "{\"column\":\"region\",\"op\":\"LIKE_PREFIX\",\"values\":[\"50%_off!\"]},"
      + "{\"column\":\"region\",\"op\":\"IS_NOT_NULL\",\"values\":[]}]", null, false );
    assertTrue( sql, sql.endsWith( "WHERE 1 = 0 AND 1 = 0 AND \"region\" LIKE '50!%!_off!!%' ESCAPE '!' AND "
      + "\"region\" IS NOT NULL" ) );
  }
}
