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

/** Creates the normal {@link Trans}, which runs the transformation with the Kettle engine. */
public class DefaultTransFactory implements TransFactory {

  @Override
  public Trans create( TransMeta transMeta, Repository rep, String name, String dirname, String filename,
                       TransMeta parentTransMeta ) throws KettleException {
    return new Trans( transMeta, rep, name, dirname, filename, parentTransMeta );
  }

  @Override
  public Trans create( TransMeta transMeta, LoggingObjectInterface parent ) throws KettleException {
    return new Trans( transMeta, parent );
  }
}
