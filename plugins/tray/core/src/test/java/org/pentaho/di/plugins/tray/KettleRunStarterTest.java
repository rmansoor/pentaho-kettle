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

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.Test;
import org.mockito.InOrder;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.step.StepMetaDataCombi;

public class KettleRunStarterTest {

  /**
   * A preview with all its rows stops the run's inputs safely. Each input is marked safe-stopped before Kettle marks it
   * stopped, or a row it puts in between stops the whole run, which then ends "Stopped" (a failed run in Tray).
   */
  @Test
  public void aPreviewStopMarksTheInputsSafeBeforeStoppingThem() {
    Trans trans = mock( Trans.class );
    TransMeta meta = mock( TransMeta.class );
    StepMetaDataCombi input = combi( "input" );
    StepMetaDataCombi after = combi( "after" );
    when( trans.getSteps() ).thenReturn( List.of( input, after ) );
    when( trans.getTransMeta() ).thenReturn( meta );
    when( meta.findPreviousSteps( same( input.stepMeta ), anyBoolean() ) ).thenReturn( List.of() );
    when( meta.findPreviousSteps( same( after.stepMeta ), anyBoolean() ) ).thenReturn( List.of( input.stepMeta ) );

    KettleRunStarter.safeStop( trans );

    InOrder order = inOrder( input.step, trans );
    order.verify( input.step ).setSafeStopped( true );
    order.verify( trans ).safeStop();
    verify( after.step, never() ).setSafeStopped( anyBoolean() );
  }

  @Test
  public void aRunWithoutStepsIsLeftAlone() {
    Trans trans = mock( Trans.class );
    when( trans.getSteps() ).thenReturn( null );
    KettleRunStarter.safeStop( trans );
    verify( trans, never() ).safeStop();
  }

  private static StepMetaDataCombi combi( String name ) {
    StepMetaDataCombi c = new StepMetaDataCombi();
    c.stepname = name;
    c.stepMeta = mock( StepMeta.class );
    c.step = mock( StepInterface.class );
    return c;
  }
}
