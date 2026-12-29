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

package org.pentaho.di.engine.configuration.impl;

import org.junit.Test;
import org.pentaho.di.engine.configuration.api.CheckedMetaStoreSupplier;
import org.pentaho.di.engine.configuration.api.RunConfigurationProvider;
import org.pentaho.di.engine.configuration.api.RunConfigurationProviderFactory;
import org.pentaho.di.engine.configuration.impl.pentaho.DefaultRunConfigurationProvider;
import org.pentaho.metastore.api.IMetaStore;
import org.pentaho.metastore.stores.memory.MemoryMetaStore;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class RunConfigurationProviderFactoryManagerImplTest {

  private final IMetaStore metaStore = new MemoryMetaStore();
  private final CheckedMetaStoreSupplier supplier = () -> metaStore;

  private static RunConfigurationProvider provider( String type ) {
    RunConfigurationProvider p = mock( RunConfigurationProvider.class );
    when( p.getType() ).thenReturn( type );
    when( p.getNames() ).thenReturn( Collections.singletonList( type + " config" ) );
    when( p.isSupported( "trans" ) ).thenReturn( true );
    return p;
  }

  @Test
  public void theBuiltInTypeComesFirstThenPluginTypes() {
    RunConfigurationProvider spark = provider( "Spark" );
    RunConfigurationProviderFactory sparkFactory = s -> {
      assertSame( supplier, s );
      return spark;
    };
    RunConfigurationProviderFactoryManagerImpl manager =
      new RunConfigurationProviderFactoryManagerImpl( Collections.singletonList( sparkFactory ) );
    List<RunConfigurationProvider> providers = manager.generateProviders( supplier );
    assertEquals( 2, providers.size() );
    assertTrue( providers.get( 0 ) instanceof DefaultRunConfigurationProvider );
    assertSame( spark, providers.get( 1 ) );
  }

  @Test
  public void aFailingPluginDoesNotHideTheOthers() {
    RunConfigurationProviderFactory broken = s -> {
      throw new IllegalStateException( "broken plugin" );
    };
    RunConfigurationProviderFactory none = s -> null;
    RunConfigurationProvider other = provider( "Other" );
    RunConfigurationProviderFactoryManagerImpl manager =
      new RunConfigurationProviderFactoryManagerImpl( Arrays.asList( broken, none, s -> other ) );
    List<RunConfigurationProvider> providers = manager.generateProviders( supplier );
    assertEquals( 2, providers.size() );
    assertSame( other, providers.get( 1 ) );
  }

  @Test
  public void theManagerOffersThePluginTypes() {
    RunConfigurationProvider spark = provider( "Spark" );
    RunConfigurationProviderFactoryManagerImpl factories =
      new RunConfigurationProviderFactoryManagerImpl( Collections.singletonList( s -> spark ) );
    RunConfigurationManager manager = new RunConfigurationManager( factories, supplier );
    assertTrue( manager.getDefaultRunConfigurationProvider() instanceof DefaultRunConfigurationProvider );
    assertEquals( Arrays.asList( "Pentaho", "Spark" ), Arrays.asList( manager.getTypes() ) );
    assertTrue( manager.getNames().contains( "Spark config" ) );
    assertTrue( manager.getNames().contains( DefaultRunConfigurationProvider.DEFAULT_CONFIG_NAME ) );
    assertSame( spark.getExecutor(), manager.getExecutor( "Spark" ) );
  }

  @Test
  public void theDefaultProviderStoresInTheSuppliedMetastore() {
    DefaultRunConfigurationProvider provider = new DefaultRunConfigurationProvider( supplier );
    org.pentaho.di.engine.configuration.impl.pentaho.DefaultRunConfiguration config =
      new org.pentaho.di.engine.configuration.impl.pentaho.DefaultRunConfiguration();
    config.setName( "stored" );
    assertTrue( provider.save( config ) );
    assertTrue( provider.getNames().contains( "stored" ) );
    assertTrue( new DefaultRunConfigurationProvider( () -> metaStore ).getNames().contains( "stored" ) );
  }
}
