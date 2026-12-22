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
