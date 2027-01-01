// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package org.pentaho.di.trans.steps.missing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.dummytrans.DummyTransMeta;

/** CWDI-624: a transformation that uses a removed or missing step type says which step and why. */
public class MissingTransStepMessageTest {

  @BeforeClass
  public static void initKettle() throws KettleException {
    KettleEnvironment.init( false );
  }

  @Test
  public void removedStepTypeIsNamed() {
    String msg = MissingTransStep.cannotRunMessage( "Read people", new MissingTrans( "Read people", "LDIFInput" ) );
    assertTrue( msg, msg.contains( "'Read people'" ) );
    assertTrue( msg, msg.contains( "LDIF Input step" ) );
    assertTrue( msg, msg.contains( "'LDIFInput'" ) );
    assertTrue( msg, msg.contains( "not part of this build" ) );

    String sas = MissingTransStep.cannotRunMessage( "Read SAS", new MissingTrans( "Read SAS", "SASInput" ) );
    assertTrue( sas, sas.contains( "SAS Input step" ) );
  }

  @Test
  public void unknownStepTypeIsNamed() {
    String msg = MissingTransStep.cannotRunMessage( "Custom", new MissingTrans( "Custom", "AcmeWidget" ) );
    assertTrue( msg, msg.contains( "'Custom'" ) );
    assertTrue( msg, msg.contains( "'AcmeWidget'" ) );
    assertTrue( msg, msg.contains( "not available in this installation" ) );
  }

  @Test
  public void otherStepMetaKeepsTheGenericMessage() {
    assertEquals( "Can't run transformation due to plugin missing",
      MissingTransStep.cannotRunMessage( "x", new DummyTransMeta() ) );
  }

  private static final String KTR = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
    + "<transformation><info><name>old-ldif</name></info>"
    + "<step><name>Read people</name><type>LDIFInput</type><copies>1</copies>"
    + "<GUI><xloc>100</xloc><yloc>100</yloc><draw>Y</draw></GUI></step>"
    + "</transformation>";

  @Test
  public void oldTransformationLoadsAndFailsAtInit() throws Exception {
    TransMeta transMeta =
      new TransMeta( new ByteArrayInputStream( KTR.getBytes( StandardCharsets.UTF_8 ) ), null, true, null, null );
    StepMeta step = transMeta.findStep( "Read people" );
    assertNotNull( step );
    assertTrue( step.isMissing() );
    assertEquals( "LDIFInput", ( (MissingTrans) step.getStepMetaInterface() ).getMissingPluginId() );

    Trans trans = new Trans( transMeta );
    try {
      trans.prepareExecution( null );
      fail( "a transformation with a removed step must not start" );
    } catch ( KettleException expected ) {
      // the step's init fails; MissingTransStep has logged the reason
    }
  }
}
