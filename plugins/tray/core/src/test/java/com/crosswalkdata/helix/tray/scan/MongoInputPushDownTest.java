/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;

/** CWDI-525: push-down into a MongoDB input, written wider than the query, through the step's public settings. */
public class MongoInputPushDownTest {

  static final ObjectMapper JSON = new ObjectMapper();

  /** Stands in for the MongoDB input's field objects: public fields, as the plugin has them. */
  public static class FakeField {
    public String m_fieldName;
    public String m_fieldPath;
    public String m_kettleType;

    FakeField( String name, String path, String type ) {
      m_fieldName = name;
      m_fieldPath = path;
      m_kettleType = type;
    }
  }

  /** Stands in for the MongoDB input's settings: the getters and setters the worker uses. */
  public static class FakeMongoMeta extends DummyTransMeta {
    String query = "";
    String fields = "";
    boolean outputJson;
    boolean pipeline;
    boolean perRow;
    List<FakeField> mongoFields = new ArrayList<>( List.of(
      new FakeField( "id", "$._id", "String" ),
      new FakeField( "region", "$.region", "String" ),
      new FakeField( "qty", "$.order.qty", "Integer" ),
      new FakeField( "price", "$.order.price", "Number" ),
      new FakeField( "open", "$.open", "Boolean" ),
      new FakeField( "placed", "$.placed", "Date" ),
      new FakeField( "sku", "$.lines[*].sku", "String" ),
      new FakeField( "order", "$.order", "String" ) ) );

    public String getJsonQuery() {
      return query;
    }

    public void setJsonQuery( String q ) {
      query = q;
    }

    public String getFieldsName() {
      return fields;
    }

    public void setFieldsName( String f ) {
      fields = f;
    }

    public boolean getOutputJson() {
      return outputJson;
    }

    public boolean getQueryIsPipeline() {
      return pipeline;
    }

    public boolean getExecuteForEachIncomingRow() {
      return perRow;
    }

    public List<FakeField> getMongoFields() {
      return mongoFields;
    }
  }

  static SourcePushDown.Outcome run( FakeMongoMeta m, String pushDown ) throws Exception {
    TransMeta t = new TransMeta();
    t.addStep( new StepMeta( MongoInputPushDown.STEP_ID, "read", m ) );
    ScanSpec scan = ScanSpec.parse( JSON.readTree( "{\"service\":\"s\",\"version\":\"v1\",\"columns\":"
      + "[{\"name\":\"id\",\"type\":\"VARCHAR\"}],\"pushDown\":" + pushDown + "}" ) );
    return SourcePushDown.apply( t, scan, "v1" );
  }

  static String push( String filters, String columns, String extra ) {
    return "{\"step\":\"read\",\"kind\":\"MONGODB_INPUT\",\"columns\":" + columns + ",\"filters\":" + filters
      + ",\"limit\":null" + extra + "}";
  }

  static String filter( String column, String op, String values ) {
    return "{\"column\":\"" + column + "\",\"op\":\"" + op + "\",\"values\":" + values + "}";
  }

  static final String GUARD_STRING = "{\"region\":{\"$not\":{\"$type\":[\"string\"]}}},{\"region\":{\"$type\":\"array\"}}";

  @Test
  public void aTextEqualityIsWrittenWithItsTypeGuard() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    SourcePushDown.Outcome o = run( m, push( "[" + filter( "region", "EQ", "[\"North\"]" ) + "]", "null", "" ) );
    assertEquals( "applied", o.state() );
    assertEquals( "{\"$or\":[{\"region\":{\"$eq\":\"North\"}}," + GUARD_STRING + "]}", m.query );
    assertEquals( "no projection asked for", "", m.fields );
    assertTrue( o.notes().toString(), o.notes().get( 0 ).contains( "1 filter(s) written as wider MongoDB conditions" ) );
    assertTrue( o.notes().toString(), o.notes().stream().anyMatch( n -> n.startsWith( "left out exact filtering" ) ) );
  }

  @Test
  public void theStepsOwnQueryIsKeptWithAnd() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    m.query = "{\"status\": \"${STATUS}\"} ";
    run( m, push( "[" + filter( "region", "IN", "[\"North\", null, \"South\"]" ) + "]", "null", "" ) );
    assertEquals( "{\"$and\": [{\"status\": \"${STATUS}\"}, {\"$or\":[{\"region\":{\"$in\":[\"North\",\"South\"]}},"
      + GUARD_STRING + "]}]}", m.query );
  }

  @Test
  public void numbersAndBooleansTakeRangesAndNotEqual() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    run( m, push( "[" + filter( "qty", "GE", "[2]" ) + "," + filter( "price", "LT", "[9.5]" ) + ","
      + filter( "open", "NE", "[false]" ) + "," + filter( "qty", "IS_NOT_NULL", "[]" ) + "]", "null", "" ) );
    JsonNode q = JSON.readTree( m.query );
    assertEquals( 4, q.path( "$and" ).size() );
    assertEquals( "{\"$or\":[{\"order.qty\":{\"$gte\":2}},{\"order.qty\":{\"$not\":{\"$type\":[\"int\",\"long\"]}}},"
      + "{\"order.qty\":{\"$type\":\"array\"}}]}", q.path( "$and" ).get( 0 ).toString() );
    assertEquals( "{\"$or\":[{\"order.price\":{\"$lt\":9.5}},{\"order.price\":{\"$not\":{\"$type\":[\"double\"]}}},"
      + "{\"order.price\":{\"$type\":\"array\"}}]}", q.path( "$and" ).get( 1 ).toString() );
    assertEquals( "{\"$or\":[{\"open\":{\"$ne\":false}},{\"open\":{\"$not\":{\"$type\":[\"bool\"]}}},"
      + "{\"open\":{\"$type\":\"array\"}}]}", q.path( "$and" ).get( 2 ).toString() );
    assertEquals( "{\"$or\":[{\"order.qty\":{\"$ne\":null}},{\"order.qty\":{\"$type\":\"array\"}}]}",
      q.path( "$and" ).get( 3 ).toString() );
  }

  @Test
  public void aTextPrefixIsAnAnchoredEscapedRegex() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    run( m, push( "[" + filter( "region", "LIKE_PREFIX", "[\"N.(x)*\"]" ) + "]", "null", "" ) );
    JsonNode q = JSON.readTree( m.query );
    assertEquals( "^N\\.\\(x\\)\\*", q.path( "$or" ).get( 0 ).path( "region" ).path( "$regex" ).asText() );
    assertTrue( java.util.regex.Pattern.compile( "^N\\.\\(x\\)\\*" ).matcher( "N.(x)*abc" ).find() );
  }

  @Test
  public void partsThatCantBeWrittenExactlyWiderAreLeftOut() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    SourcePushDown.Outcome o = run( m, push( "[" + filter( "region", "GT", "[\"M\"]" ) + ","
      + filter( "region", "NE", "[\"M\"]" ) + "," + filter( "qty", "IS_NULL", "[]" ) + ","
      + filter( "sku", "EQ", "[\"A1\"]" ) + "," + filter( "placed", "EQ", "[19000]" ) + ","
      + filter( "region", "EQ", "[\"${HOME}\"]" ) + "," + filter( "region", "EQ", "[\"50%%\"]" ) + ","
      + filter( "qty", "EQ", "[\"5\"]" ) + "," + filter( "qty", "EQ", "[0.1]" ) + ","
      + "{\"op\":\"OR\",\"terms\":[" + filter( "qty", "EQ", "[1]" ) + "," + filter( "region", "LT", "[\"x\"]" ) + "]},"
      + filter( "missing", "EQ", "[1]" ) + "]", "null", "" ) );
    assertEquals( "applied", o.state() );
    assertEquals( "nothing was written", "", m.query );
    String notes = String.join( "\n", o.notes() );
    for ( String expected : List.of( "a filter on region: text a range", "a filter on region: text <>",
      "a filter on qty: IS NULL", "a filter on sku: its path isn't a plain chain", "a filter on placed: a field of type Date",
      "a filter on region: a text that looks like a variable", "a filter on qty: a value that isn't a number",
      "a filter on qty: a number MongoDB can't hold exactly", "an OR filter, since one of its terms can't be written",
      "a filter on missing: the step has no such field" ) ) {
      assertTrue( expected + " in\n" + notes, notes.contains( expected ) );
    }
    assertEquals( 2, o.notes().stream().filter( n -> n.contains( "looks like a variable" ) ).count() );
    assertFalse( notes, notes.contains( "exact filtering" ) );
  }

  @Test
  public void anOrOfWritableTermsIsAnOrOfWiderConditions() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    run( m, push( "[{\"op\":\"OR\",\"terms\":[" + filter( "qty", "EQ", "[1]" ) + "," + filter( "region", "EQ",
      "[\"x\"]" ) + "]}]", "null", "" ) );
    JsonNode q = JSON.readTree( m.query );
    assertEquals( 2, q.path( "$or" ).size() );
    assertEquals( 3, q.path( "$or" ).get( 0 ).path( "$or" ).size() );
  }

  @Test
  public void aProjectionIsWrittenForTheNeededPaths() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    run( m, push( "[]", "[\"qty\",\"price\",\"sku\",\"order\",\"region\"]", "" ) );
    assertEquals( "cut at the array part, and order.* left to order", "{\"lines\":1,\"order\":1,\"region\":1}",
      m.fields );
    FakeMongoMeta none = new FakeMongoMeta();
    run( none, push( "[]", "[]", "" ) );
    assertEquals( "{\"_id\":1}", none.fields );
    FakeMongoMeta own = new FakeMongoMeta();
    own.fields = "{\"region\": 1}";
    SourcePushDown.Outcome o = run( own, push( "[]", "[\"qty\"]", "" ) );
    assertEquals( "{\"region\": 1}", own.fields );
    assertTrue( o.notes().toString(), o.notes().contains( "left out the columns: the step has a projection of its own" ) );
  }

  @Test
  public void theLimitIsLeftOutAndTheScanNeverStopsEarlyAfterAWrittenFilter() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    String p = "{\"step\":\"read\",\"kind\":\"MONGODB_INPUT\",\"columns\":null,\"filters\":["
      + filter( "qty", "EQ", "[1]" ) + "],\"limit\":10,\"stopAfter\":10}";
    SourcePushDown.Outcome o = run( m, p );
    assertEquals( 0, o.stopAfter() );
    assertTrue( o.notes().toString(), o.notes().contains( "left out the limit: a MongoDB input has no row limit this "
      + "worker sets" ) );
    assertTrue( o.notes().toString(), o.notes().contains( "no stop after 10 rows: a filter was left out" ) );
  }

  @Test
  public void jsonOutputPipelinesAndPerRowQueriesTakeNothing() throws Exception {
    for ( int i = 0; i < 3; i++ ) {
      FakeMongoMeta m = new FakeMongoMeta();
      m.outputJson = i == 0;
      m.pipeline = i == 1;
      m.perRow = i == 2;
      SourcePushDown.Outcome o = run( m, push( "[" + filter( "qty", "EQ", "[1]" ) + "]", "[\"qty\"]", "" ) );
      assertEquals( "not_pushable", o.state() );
      assertEquals( "", m.query );
      assertEquals( "", m.fields );
    }
  }

  @Test
  public void everyWrittenQueryIsJsonWithoutVariableMarks() throws Exception {
    FakeMongoMeta m = new FakeMongoMeta();
    run( m, push( "[" + filter( "region", "IN", "[\"a\\\"b\", \"c\\\\d\", \"\u00e9\"]" ) + ","
      + filter( "region", "LIKE_PREFIX", "[\"x{2}\"]" ) + "]", "[\"region\"]", "" ) );
    JsonNode q = JSON.readTree( m.query );
    assertEquals( "a\"b", q.path( "$and" ).get( 0 ).path( "$or" ).get( 0 ).path( "region" ).path( "$in" ).get( 0 )
      .asText() );
    assertFalse( m.query, m.query.contains( "${" ) || m.query.contains( "$[" ) || m.query.contains( "%%" ) );
    assertNull( JSON.readTree( m.fields ).get( "_id" ) );
  }
}
