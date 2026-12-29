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

import org.pentaho.di.core.util.Utils;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The process-wide {@link TransFactoryManager}. A run configuration's executor registers its factory when the
 * configuration is applied (extension point SpoonTransBeforeStart); Spoon, Pan and the Transformation job entry then
 * create the {@link Trans} through {@link #getTransFactory(String)}. Without a registration, and without a run
 * configuration, the Kettle engine's {@link DefaultTransFactory} is used, so nothing changes for normal runs.
 */
public class DefaultTransFactoryManager implements TransFactoryManager {

  private static DefaultTransFactoryManager instance;

  private final TransFactory defaultFactory = new DefaultTransFactory();
  private final Map<String, TransFactory> factories = new ConcurrentHashMap<>();

  public static synchronized DefaultTransFactoryManager getInstance() {
    if ( instance == null ) {
      instance = new DefaultTransFactoryManager();
    }
    return instance;
  }

  @Override
  public void registerFactory( String runConfiguration, TransFactory factory ) {
    if ( Utils.isEmpty( runConfiguration ) ) {
      return;
    }
    if ( factory == null ) {
      factories.remove( runConfiguration );
    } else {
      factories.put( runConfiguration, factory );
    }
  }

  @Override
  public TransFactory getTransFactory( String runConfiguration ) {
    if ( Utils.isEmpty( runConfiguration ) ) {
      return defaultFactory;
    }
    return factories.getOrDefault( runConfiguration, defaultFactory );
  }
}
