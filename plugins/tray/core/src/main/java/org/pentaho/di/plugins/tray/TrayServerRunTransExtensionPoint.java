/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.trans.Trans;

/**
 * A server run starts only pipelines of its package. Kettle tries a file on this worker when a pipeline it is told to
 * call isn't in the repository, or before it looks there; such a transformation doesn't start.
 */
@ExtensionPoint( id = "TrayServerRunTrans", extensionPointId = "TransformationPrepareExecution",
  description = "Keeps runs of the Pentaho Server to the pipelines the server sent" )
public class TrayServerRunTransExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) throws KettleException {
    ServerRunRepository owner = object instanceof Trans ? ServerRunRepository.ownerOf( object ) : null;
    if ( owner == null ) {
      return;
    }
    Trans trans = (Trans) object;
    if ( owner.isForeign( trans.getTransMeta() ) ) {
      ServerRunRepository.failCaller( trans.getParentTrans(), trans );
      throw new KettleException( "The transformation " + trans.getName() + " isn't in the package the Pentaho Server "
        + "sent for this run, so it doesn't start" );
    }
    trans.setMetaStore( owner.metaStore() ); // not this worker's
  }
}
