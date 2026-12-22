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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;

/** trayRows on real Kettle (CWDI-332): the rows of a step, their values, and the same loading rules as a run. */
public class KettleRowOpenerTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  @BeforeClass
  public static void kettle() throws Exception {
    KettleEnvironment.init( false );
  }

  private static String file( String name ) throws Exception {
    return new File( KettleRowOpenerTest.class.getResource( name ).toURI() ).getAbsolutePath();
  }

  private static TrayRunRequest request( String type, String path, String parameters ) throws Exception {
    return TrayRunRequest.parse( JSON.readTree( "{\"trayJobId\":\"0b6f4c1e-8f6a-4d55-9a54-0a3f1c2d3e4f\","
      + "\"kind\":\"trans\",\"source\":{\"type\":\"" + type + "\",\"path\":" + JSON.writeValueAsString( path ) + "}"
      + ( parameters == null ? "" : ",\"parameters\":" + parameters ) + "}" ) );
  }

  /** Every row line, and the end's error, of one read. */
  private static List<String> read( TrayRunRequest r, String step, StringBuilder error ) throws Exception {
    RowFeed feed = new RowFeed();
    TrayRowsServlet.Reading reading = new KettleRowOpener( null ).open( r, step, feed );
    List<String> lines = new ArrayList<>();
    try {
      reading.start();
      while ( true ) {
        RowFeed.Item item = feed.take( 30_000 );
        if ( item == null ) {
          fail( "no end within 30 s" );
        }
        if ( item instanceof RowFeed.End end ) {
          if ( end.error() != null ) {
            error.append( end.error() );
          }
          return lines;
        }
        lines.add( ( (RowFeed.Row) item ).json() );
      }
    } finally {
      feed.close();
      reading.stop();
    }
  }

  @Test
  public void readsTheStepsRowsWithTheirFieldsAndParameters() throws Exception {
    TrayRunRequest r = request( "file", file( "/rows/numbers.ktr" ), "{\"COUNT\":\"3\"}" );
    RowFeed feed = new RowFeed();
    TrayRowsServlet.Reading reading = new KettleRowOpener( null ).open( r, "seq", feed );
    List<Map<String, Object>> fields = reading.fields();
    reading.stop(); // never started: lets go without waiting
    assertEquals( List.of( "label", "day", "amount", "id", "empty" ), fields.stream().map( f -> f.get( "name" ) )
      .toList() );
    assertEquals( "BigNumber", fields.get( 2 ).get( "type" ) );

    StringBuilder error = new StringBuilder();
    List<String> rows = read( r, "seq", error );
    assertEquals( "", error.toString() );
    assertEquals( 3, rows.size() ); // COUNT=3, not the default 5
    List<?> first = JSON.readValue( rows.get( 0 ), List.class );
    assertEquals( "a \"quoted\" text", first.get( 0 ) );
    assertTrue( String.valueOf( first.get( 1 ) ), String.valueOf( first.get( 1 ) ).startsWith( "2026-12-2" ) );
    assertTrue( rows.get( 0 ), rows.get( 0 ).contains( "12345678901234567890.25" ) ); // no precision lost
    assertEquals( 7, ( (Number) first.get( 3 ) ).intValue() );
    assertNull( first.get( 4 ) );
  }

  @Test
  public void anEarlierStepCanBeReadToo() throws Exception {
    List<String> rows = read( request( "file", file( "/rows/numbers.ktr" ), null ), "gen", new StringBuilder() );
    assertEquals( 5, rows.size() );
    assertEquals( 5, JSON.readValue( rows.get( 0 ), List.class ).size() );
  }

  @Test
  public void stoppingEarlyEndsTheTransformation() throws Exception {
    RowFeed feed = new RowFeed();
    TrayRowsServlet.Reading reading = new KettleRowOpener( null )
      .open( request( "file", file( "/rows/numbers.ktr" ), "{\"COUNT\":\"10000000\"}" ), "seq", feed );
    reading.start();
    assertTrue( feed.take( 30_000 ) instanceof RowFeed.Row );
    long began = System.nanoTime();
    feed.close();
    reading.stop(); // returns once the transformation has stopped
    assertTrue( "stopped within 10 s", System.nanoTime() - began < 10_000_000_000L );
  }

  @Test
  public void theSameLoadingRulesAsARun() throws Exception {
    try {
      new KettleRowOpener( null ).open( request( "file", "/no/such/file.ktr", null ), "seq", new RowFeed() );
      fail();
    } catch ( TrayRunServlet.NotFoundException e ) {
      assertEquals( "no file /no/such/file.ktr on this worker", e.getMessage() );
    }
    try {
      // A Carte without a repository refuses repository sources, as for a run.
      new KettleRowOpener( null ).open( request( "repository", "/public/t", null ), "seq", new RowFeed() );
      fail();
    } catch ( TrayRunServlet.NotFoundException e ) {
      assertEquals( "this Carte has no repository configured", e.getMessage() );
    }
    try {
      new KettleRowOpener( null ).open( request( "file", file( "/rows/numbers.ktr" ), null ), "nope",
        new RowFeed() );
      fail();
    } catch ( TrayRunServlet.NotFoundException e ) {
      assertEquals( "no step 'nope' in transformation numbers", e.getMessage() );
    }
  }
}
