/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.job.Job;
import org.pentaho.di.www.CarteObjectEntry;
import org.pentaho.di.www.CarteSingleton;
import org.pentaho.di.www.JobMap;

/** Every job and sub-job on this Carte is followed for the Tray page, whoever started it (CWDI-247). */
@ExtensionPoint( id = "TrayJobStart", extensionPointId = "JobStart",
  description = "Follows a job's entries for Tray, the worker registry" )
public class TrayJobStartExtensionPoint implements ExtensionPointInterface {

  static final SubRuns SUB_RUNS = new SubRuns( SubRuns.MAX_KEPT );

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    // Only for a worker that answers Tray's question: not in Spoon, Kitchen or a Carte without Tray.
    TrayRegistrationService running = TrayCarte.running();
    if ( running != null && running.config().isRunLogServed() && object instanceof Job job ) {
      SubRuns.quietly( () -> SUB_RUNS.follow( job, TrayJobStartExtensionPoint::held ) );
    }
  }

  private static Job held( String runId ) {
    JobMap jobs = CarteSingleton.getInstance().getJobMap();
    for ( CarteObjectEntry e : jobs.getJobObjects() ) {
      if ( runId.equals( e.getId() ) ) {
        return jobs.getJob( e );
      }
    }
    return null;
  }
}
