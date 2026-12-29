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

/** Gives the {@link TransFactory} of a run configuration. */
public interface TransFactoryManager {

  /** Uses {@code factory} for transformations run with the run configuration {@code runConfiguration}. */
  void registerFactory( String runConfiguration, TransFactory factory );

  /** @return the factory registered for {@code runConfiguration}, or the Kettle engine's factory */
  TransFactory getTransFactory( String runConfiguration );
}
