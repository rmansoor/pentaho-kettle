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

package org.pentaho.di.engine.configuration.api;

/**
 * Creates the {@link RunConfigurationProvider} of one run configuration type. A plugin adds a run configuration type
 * (for example Spark) by registering an implementation as a service plugin
 * ({@code org.pentaho.di.core.service.ServiceProvider}); the run configuration manager loads all of them.
 */
public interface RunConfigurationProviderFactory {

  /**
   * @param metaStoreSupplier the metastore the provider stores its run configurations in
   * @return a provider that reads and writes its run configurations through {@code metaStoreSupplier}
   */
  RunConfigurationProvider getProvider( CheckedMetaStoreSupplier metaStoreSupplier );
}
