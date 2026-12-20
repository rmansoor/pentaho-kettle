/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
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

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.trans.Trans;
import org.pentaho.metastore.api.IMetaStore;

/**
 * A server run starts only pipelines of its package. Kettle tries a file on this worker when a pipeline it is told to
 * call isn't in the repository, or before it looks there; such a transformation doesn't start.
 */
@ExtensionPoint( id = "TrayServerRunTrans", extensionPointId = "TransformationPrepareExecution",
  description = "Keeps runs of the Pentaho Server to the pipelines the server sent" )
public class TrayServerRunTransExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) throws KettleException {
    if ( object instanceof Trans trans && trans.getTransMeta() != null && ServerRunRepository.isForeign(
      trans.getTransMeta().getRepository(), trans.getTransMeta().getObjectId() ) ) {
      throw new KettleException( "The transformation " + trans.getTransMeta().getName() + " isn't in the package the Pentaho Server "
        + "sent for this run, so it doesn't start" );
    }
    if ( object instanceof Trans trans && trans.getTransMeta() != null ) {
      IMetaStore own = ServerRunRepository.metaStoreOf( trans.getTransMeta().getRepository() );
      if ( own != null ) {
        trans.setMetaStore( own ); // not this worker's
      }
    }
  }
}
