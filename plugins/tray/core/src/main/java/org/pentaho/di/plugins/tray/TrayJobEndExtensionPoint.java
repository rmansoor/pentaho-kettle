/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.time.Instant;

import org.pentaho.di.core.extension.ExtensionPoint;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.job.Job;

/**
 * A job on this Carte has ended (CWDI-341): its end is noted, and Tray hears of it at once instead of with the next
 * heartbeat, so the slot can take the next job. Sub-runs are left out; only what Carte holds takes a slot.
 */
@ExtensionPoint( id = "TrayJobEnd", extensionPointId = "JobFinish",
  description = "Tells Tray, the worker registry, at once that a job has ended" )
public class TrayJobEndExtensionPoint implements ExtensionPointInterface {

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) {
    if ( object instanceof Job any && TrayCarte.running() != null ) {
      RunUsage.noteCurrentThread( any ); // CWDI-368: Kettle calls this in the thread that ran the job
    }
    if ( object instanceof Job job && job.getParentJob() == null && job.getParentTrans() == null ) {
      RunEnds.ended( job, Instant.now() );
      EndedRuns.ended( job, job.getLogChannelId() ); // CWDI-645
      TrayRegistrationService running = TrayCarte.running();
      if ( running != null ) {
        // Kettle sets its final state a moment after this call: the heartbeat waits for it.
        running.runEnded( () -> !job.isActive() );
      }
    }
  }
}
