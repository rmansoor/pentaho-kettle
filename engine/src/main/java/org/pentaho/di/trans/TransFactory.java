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

import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.repository.Repository;

/**
 * Creates the {@link Trans} that runs a transformation. The Kettle engine uses {@link DefaultTransFactory}; a plugin
 * can register another factory for a run configuration (for example one that runs the transformation on Spark) with
 * {@link DefaultTransFactoryManager#registerFactory(String, TransFactory)}.
 */
public interface TransFactory {

  /** As {@link Trans#Trans(TransMeta, Repository, String, String, String, TransMeta)}: Spoon and Pan. */
  Trans create( TransMeta transMeta, Repository rep, String name, String dirname, String filename,
                TransMeta parentTransMeta ) throws KettleException;

  /** As {@link Trans#Trans(TransMeta, LoggingObjectInterface)}: a transformation run by a job or another caller. */
  Trans create( TransMeta transMeta, LoggingObjectInterface parent ) throws KettleException;
}
