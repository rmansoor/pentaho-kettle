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

import org.pentaho.di.core.exception.KettlePluginException;
import org.pentaho.di.core.service.PluginServiceLoader;
import org.pentaho.di.engine.configuration.api.CheckedMetaStoreSupplier;
import org.pentaho.di.engine.configuration.api.RunConfigurationProvider;
import org.pentaho.di.engine.configuration.api.RunConfigurationProviderFactory;
import org.pentaho.di.engine.configuration.api.RunConfigurationProviderFactoryManager;
import org.pentaho.di.engine.configuration.impl.pentaho.DefaultRunConfigurationProviderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The run configuration types: the built-in "Pentaho" type first, then every {@link RunConfigurationProviderFactory}
 * that a plugin registers as a service. The plugin services are read once, when the instance is created.
 */
public class RunConfigurationProviderFactoryManagerImpl implements RunConfigurationProviderFactoryManager {

  private static final Logger LOGGER = LoggerFactory.getLogger( RunConfigurationProviderFactoryManagerImpl.class );
  private static RunConfigurationProviderFactoryManagerImpl instance;

  private final List<RunConfigurationProviderFactory> factories;

  public static synchronized RunConfigurationProviderFactoryManagerImpl getInstance() {
    if ( instance == null ) {
      instance = new RunConfigurationProviderFactoryManagerImpl( pluginFactories() );
    }
    return instance;
  }

  /** @param pluginFactories the factories of plugins; the built-in factory is always added in front */
  RunConfigurationProviderFactoryManagerImpl( List<RunConfigurationProviderFactory> pluginFactories ) {
    factories = new ArrayList<>();
    factories.add( new DefaultRunConfigurationProviderFactory() );
    factories.addAll( pluginFactories );
  }

  private static List<RunConfigurationProviderFactory> pluginFactories() {
    try {
      return new ArrayList<>( PluginServiceLoader.loadServices( RunConfigurationProviderFactory.class ) );
    } catch ( KettlePluginException e ) {
      LOGGER.warn( "Unable to load the run configuration types of plugins", e );
      return Collections.emptyList();
    }
  }

  @Override
  public List<RunConfigurationProvider> generateProviders( CheckedMetaStoreSupplier metaStoreSupplier ) {
    List<RunConfigurationProvider> providers = new ArrayList<>();
    for ( RunConfigurationProviderFactory factory : factories ) {
      try {
        RunConfigurationProvider provider = factory.getProvider( metaStoreSupplier );
        if ( provider != null ) {
          providers.add( provider );
        }
      } catch ( RuntimeException e ) {
        // one broken plugin must not take the built-in run configurations with it
        LOGGER.warn( "Run configuration type of " + factory.getClass().getName() + " is not available", e );
      }
    }
    return providers;
  }

  List<RunConfigurationProviderFactory> getFactories() {
    return Collections.unmodifiableList( factories );
  }
}
