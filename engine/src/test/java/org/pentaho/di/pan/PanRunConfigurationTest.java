/*! ******************************************************************************
 *
 * Pentaho Data Integration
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

package org.pentaho.di.pan;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.trans.DefaultTransFactoryManager;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransFactory;
import org.pentaho.di.trans.TransMeta;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/** Pan's -runconfig: the transformation is created through the run configuration's factory. */
public class PanRunConfigurationTest {

  private static final String RUN_CONFIG = "pan-run-config-test";

  @BeforeClass
  public static void init() throws KettleException {
    KettleEnvironment.init();
  }

  @After
  public void unregister() {
    DefaultTransFactoryManager.getInstance().registerFactory( RUN_CONFIG, null );
  }

  private static class OtherEngineTrans extends Trans {
    OtherEngineTrans( TransMeta transMeta ) {
      super( transMeta );
    }
  }

  @Test
  public void theRegisteredEngineCreatesTheTransformation() throws KettleException {
    DefaultTransFactoryManager.getInstance().registerFactory( RUN_CONFIG, new TransFactory() {
      @Override
      public Trans create( TransMeta transMeta, Repository rep, String name, String dirname, String filename,
                           TransMeta parentTransMeta ) {
        return new OtherEngineTrans( transMeta );
      }

      @Override
      public Trans create( TransMeta transMeta, LoggingObjectInterface parent ) {
        return new OtherEngineTrans( transMeta );
      }
    } );
    TransMeta meta = new TransMeta();
    meta.setName( "t" );
    PanCommandExecutor pan = new PanCommandExecutor( PanCommandExecutor.class, new LogChannel( "test" ) );
    Trans trans = pan.applyRunConfiguration( new Trans( meta ), RUN_CONFIG, null );
    assertEquals( OtherEngineTrans.class, trans.getClass() );
    assertSame( meta, trans.getTransMeta() );
  }

  @Test
  public void bothSpellingsOfTheOptionSetTheRunConfiguration() {
    for ( String spelling : new String[] { "-runconfig=spark", "-runConfig=spark", "-runConfig:spark" } ) {
      StringBuilder runConfig = new StringBuilder();
      CommandLineOption[] options = { new CommandLineOption( Pan.OPTION_RUN_CONFIG, "", runConfig ),
        Pan.runConfigAlias( runConfig ) };
      CommandLineOption.parseArguments( new java.util.ArrayList<>( java.util.List.of( spelling ) ), options,
        new LogChannel( "test" ) );
      assertEquals( spelling, "spark", runConfig.toString() );
    }
  }

  @Test
  public void anUnknownRunConfigurationKeepsTheKettleEngine() throws KettleException {
    TransMeta meta = new TransMeta();
    meta.setName( "t" );
    PanCommandExecutor pan = new PanCommandExecutor( PanCommandExecutor.class, new LogChannel( "test" ) );
    Trans trans = pan.applyRunConfiguration( new Trans( meta ), "no-such-config", null );
    assertEquals( Trans.class, trans.getClass() );
    assertSame( meta, trans.getTransMeta() );
  }
}
