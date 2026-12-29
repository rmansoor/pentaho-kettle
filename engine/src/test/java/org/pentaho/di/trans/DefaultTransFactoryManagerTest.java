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

package org.pentaho.di.trans;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.repository.Repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class DefaultTransFactoryManagerTest {

  private DefaultTransFactoryManager manager;

  @BeforeClass
  public static void init() throws KettleException {
    KettleEnvironment.init();
  }

  @Before
  public void setUp() {
    manager = new DefaultTransFactoryManager();
  }

  /** A factory that records which run configuration's transformations it created. */
  private static class RecordingFactory implements TransFactory {
    int created;

    @Override
    public Trans create( TransMeta transMeta, Repository rep, String name, String dirname, String filename,
                         TransMeta parentTransMeta ) {
      created++;
      return new Trans( transMeta );
    }

    @Override
    public Trans create( TransMeta transMeta, LoggingObjectInterface parent ) {
      created++;
      return new Trans( transMeta, parent );
    }
  }

  @Test
  public void withoutRegistrationTheKettleEngineIsUsed() throws KettleException {
    assertTrue( manager.getTransFactory( null ) instanceof DefaultTransFactory );
    assertTrue( manager.getTransFactory( "" ) instanceof DefaultTransFactory );
    assertTrue( manager.getTransFactory( "unknown" ) instanceof DefaultTransFactory );
    TransMeta meta = new TransMeta();
    meta.setName( "t" );
    Trans trans = manager.getTransFactory( "unknown" ).create( meta, null );
    assertEquals( Trans.class, trans.getClass() );
    assertSame( meta, trans.getTransMeta() );
  }

  @Test
  public void aRegisteredFactoryIsUsedForItsRunConfigurationOnly() throws KettleException {
    RecordingFactory spark = new RecordingFactory();
    manager.registerFactory( "spark", spark );
    assertSame( spark, manager.getTransFactory( "spark" ) );
    assertTrue( manager.getTransFactory( "Pentaho local" ) instanceof DefaultTransFactory );
    manager.getTransFactory( "spark" ).create( new TransMeta(), null );
    assertEquals( 1, spark.created );
  }

  @Test
  public void registeringAgainReplacesAndNullRemoves() {
    RecordingFactory first = new RecordingFactory();
    RecordingFactory second = new RecordingFactory();
    manager.registerFactory( "rc", first );
    manager.registerFactory( "rc", second );
    assertSame( second, manager.getTransFactory( "rc" ) );
    manager.registerFactory( "rc", null );
    assertTrue( manager.getTransFactory( "rc" ) instanceof DefaultTransFactory );
    manager.registerFactory( null, first );
    assertTrue( manager.getTransFactory( null ) instanceof DefaultTransFactory );
  }

  @Test
  public void oneProcessWideInstance() {
    assertSame( DefaultTransFactoryManager.getInstance(), DefaultTransFactoryManager.getInstance() );
  }
}
