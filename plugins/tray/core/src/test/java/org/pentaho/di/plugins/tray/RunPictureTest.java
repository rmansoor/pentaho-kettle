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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.pentaho.di.core.NotePadMeta;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransHopMeta;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.BaseStepData.StepExecutionStatus;
import org.pentaho.di.trans.step.StepErrorMeta;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaDataCombi;
import org.pentaho.di.trans.steps.missing.MissingTrans;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;

/** What Tray may see of a transformation (CWDI-247), and above all what it may not. */
public class RunPictureTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static StepInterface copy( long written, long ms, long errors, StepExecutionStatus status ) {
    StepInterface s = mock( StepInterface.class );
    when( s.getLinesWritten() ).thenReturn( written );
    when( s.getRuntime() ).thenReturn( ms );
    when( s.getErrors() ).thenReturn( errors );
    when( s.getStatus() ).thenReturn( status );
    return s;
  }

  private static Map<String, Object> row( StepInterface... copies ) {
    List<StepMetaDataCombi> steps = new ArrayList<>();
    for ( StepInterface s : copies ) {
      StepMetaDataCombi c = new StepMetaDataCombi();
      c.stepname = "a";
      c.step = s;
      steps.add( c );
    }
    Trans trans = mock( Trans.class );
    when( trans.getSteps() ).thenReturn( steps );
    List<Map<String, Object>> rows = RunPicture.steps( trans );
    assertEquals( 1, rows.size() );
    return rows.get( 0 );
  }

  @Test
  public void aLayoutHoldsNoSettingsSqlConnectionsOrVariables() throws Exception {
    DatabaseMeta db = mock( DatabaseMeta.class );
    when( db.getName() ).thenReturn( "connection-canary" );
    when( db.getPassword() ).thenReturn( "password-canary" );
    TableInputMeta input = new TableInputMeta() {
      @Override
      public boolean supportsErrorHandling() {
        return true;
      }
    };
    input.setSQL( "select sql-canary" );
    input.setDatabaseMeta( db );
    TransMeta meta = new TransMeta();
    meta.setFilename( "/home/file-canary.ktr" );
    meta.addDatabase( db );
    meta.setVariable( "CUSTOMER", "variable-canary" );
    StepMeta read = new StepMeta( "Read ${CUSTOMER}", input );
    read.setDescription( "description-canary" );
    read.setLocation( 10, 20 );
    StepMeta bad = new StepMeta( "Bad rows", new MissingTrans( "Bad rows", "SapInput" ) );
    StepErrorMeta errors = new StepErrorMeta( meta, read, bad );
    errors.setEnabled( true );
    read.setStepErrorMeta( errors );
    meta.addStep( read );
    meta.addStep( bad );
    meta.addTransHop( new TransHopMeta( read, bad, false ) );
    meta.addNote( new NotePadMeta( "for ${CUSTOMER}", 1, 2, 3, 4 ) );

    String text = JSON.writeValueAsString( RunPicture.layout( meta ) );
    assertFalse( text, text.contains( "canary" ) );
    JsonNode layout = JSON.readTree( text );
    assertEquals( "Read ${CUSTOMER}", layout.at( "/nodes/0/name" ).asText() );
    assertEquals( 10, layout.at( "/nodes/0/x" ).asInt() );
    assertEquals( "SapInput", layout.at( "/nodes/1/type" ).asText() );
    assertTrue( layout.at( "/nodes/1/missing" ).asBoolean() );
    assertEquals( "error", layout.at( "/hops/0/kind" ).asText() );
    assertFalse( layout.at( "/hops/0/enabled" ).asBoolean() );
    assertEquals( "{\"text\":\"for ${CUSTOMER}\",\"x\":1,\"y\":2,\"width\":3,\"height\":4}", layout.at( "/notes/0" ).toString() );
  }

  @Test
  public void aHugeTransformationIsCutAndSaysSo() {
    TransMeta meta = new TransMeta();
    for ( int i = 0; i <= RunPicture.MAX_NODES; i++ ) {
      meta.getSteps().add( new StepMeta( "step " + i, null ) );
    }
    Map<String, Object> layout = RunPicture.layout( meta );
    assertEquals( RunPicture.MAX_NODES, ( (List<?>) layout.get( "nodes" ) ).size() );
    assertEquals( true, layout.get( "truncated" ) );
    assertEquals( 199, RunPicture.clip( "x".repeat( 199 ) + "😀", 200 ).length() );
  }

  @Test
  public void copiesOfAStepAreOneRow() {
    Map<String, Object> row = row( copy( 100, 1000, 0, StepExecutionStatus.STATUS_FINISHED ),
      copy( 50, 2000, 0, StepExecutionStatus.STATUS_RUNNING ) );
    assertEquals( 150L, row.get( "written" ) );
    assertEquals( 2000L, row.get( "ms" ) );
    assertEquals( 75L, row.get( "rowsPerSecond" ) );
    assertEquals( "running", row.get( "state" ) );
  }

  @Test
  public void aStepsStateSaysTheWorstOfItsCopies() {
    assertEquals( "failed", row( copy( 0, 0, 1, StepExecutionStatus.STATUS_FINISHED ) ).get( "state" ) );
    assertEquals( "stopped", row( copy( 0, 0, 0, StepExecutionStatus.STATUS_FINISHED ),
      copy( 0, 0, 0, StepExecutionStatus.STATUS_STOPPED ) ).get( "state" ) );
    assertEquals( "waiting", row( copy( 0, 0, 0, StepExecutionStatus.STATUS_EMPTY ) ).get( "state" ) );
    assertEquals( "paused", row( copy( 0, 0, 0, StepExecutionStatus.STATUS_PAUSED ) ).get( "state" ) );
    assertEquals( List.of(), RunPicture.steps( mock( Trans.class, i -> null ) ) );
  }
}
