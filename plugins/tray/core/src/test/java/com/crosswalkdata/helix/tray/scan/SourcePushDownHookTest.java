/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;

/** CWDI-511: a source step from a plugin the worker can't link takes the push-down through its hook. */
public class SourcePushDownHookTest {

  /** Stands in for the Connector input of helix-connectors-kettle. */
  public static class HookedMeta extends DummyTransMeta {
    String json;
    VariableSpace space;
    List<String> leave = List.of();
    RuntimeException fail;

    public List<String> applyPushDown( String json, VariableSpace space ) {
      if ( fail != null ) {
        throw fail;
      }
      this.json = json;
      this.space = space;
      return new ArrayList<>( leave );
    }
  }

  static TransMeta pipeline( Object source ) {
    TransMeta t = new TransMeta();
    t.addStep( new StepMeta( "read", (DummyTransMeta) source ) );
    return t;
  }

  static ScanSpec scan( String pushDown ) throws Exception {
    return ScanSpec.parse( new ObjectMapper().readTree( "{\"service\":\"s\",\"version\":\"v1\",\"columns\":"
      + "[{\"name\":\"id\",\"type\":\"INTEGER\"}],\"pushDown\":" + pushDown + "}" ) );
  }

  static final String PUSH = "{\"step\":\"read\",\"kind\":\"CONNECTOR_INPUT\",\"columns\":[\"id\"],\"filters\":"
    + "[{\"column\":\"id\",\"op\":\"GE\",\"values\":[2]}],\"limit\":null,\"stopAfter\":7}";

  @Test
  public void theStepGetsThePushDownAndTheScanStopsWhenItLeftNothingOut() throws Exception {
    HookedMeta m = new HookedMeta();
    TransMeta t = pipeline( m );
    SourcePushDown.Outcome o = SourcePushDown.apply( t, scan( PUSH ), "v1" );
    assertEquals( "applied", o.state() );
    assertEquals( 7, o.stopAfter() );
    assertTrue( m.json.contains( "\"GE\"" ) && m.json.contains( "\"stopAfter\":7" ) );
    assertSame( t, m.space );
    assertTrue( o.notes().toString(), o.notes().get( 0 ).contains( "handed to the step" ) );
  }

  @Test
  public void aPartTheStepLeftOutKeepsEveryRow() throws Exception {
    HookedMeta m = new HookedMeta();
    m.leave = List.of( "an OR filter (a connector read takes AND only)" );
    SourcePushDown.Outcome o = SourcePushDown.apply( pipeline( m ), scan( PUSH ), "v1" );
    assertEquals( "applied", o.state() );
    assertEquals( 0, o.stopAfter() );
    assertTrue( o.notes().toString(), o.notes().contains( "left out an OR filter (a connector read takes AND only)" ) );
    assertTrue( o.notes().toString(), o.notes().contains( "no stop after 7 rows: a filter was left out" ) );
  }

  @Test
  public void aStepThatCantTakeItFailsTheScan() throws Exception {
    HookedMeta m = new HookedMeta();
    m.fail = new IllegalStateException( "the connection lake can't be described" );
    SourcePushDown.Outcome o = SourcePushDown.apply( pipeline( m ), scan( PUSH ), "v1" );
    assertEquals( "failed", o.state() );
    assertTrue( o.notes().get( 0 ), o.notes().get( 0 ).endsWith( "the connection lake can't be described" ) );
  }

  @Test
  public void onAnotherVersionTheHookIsNotCalled() throws Exception {
    HookedMeta m = new HookedMeta();
    assertEquals( "version_mismatch", SourcePushDown.apply( pipeline( m ), scan( PUSH ), "v2" ).state() );
    assertNull( m.json );
  }

  @Test
  public void aStepWithoutAHookIsNotPushable() throws Exception {
    assertNull( SourcePushDown.hook( new DummyTransMeta() ) );
    SourcePushDown.Outcome o = SourcePushDown.apply( pipeline( new DummyTransMeta() ), scan( PUSH ), "v1" );
    assertEquals( "not_pushable", o.state() );
  }
}
