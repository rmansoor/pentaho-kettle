/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.trans.step.StepMetaDataCombi;

/** A step finished, in its own thread: its thread's figures count towards its run (CWDI-368). */
@ExtensionPoint( id = "TrayStepUsage", extensionPointId = "StepFinished",
  description = "Notes what a step's thread used, for Tray, the worker registry" )
public class TrayStepUsageExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    if ( TrayCarte.running() != null && object instanceof StepMetaDataCombi combi && combi.step != null ) {
      RunUsage.noteCurrentThread( combi.step.getTrans() );
    }
  }
}
