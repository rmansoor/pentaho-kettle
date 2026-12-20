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
import org.pentaho.di.core.util.Utils;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobExecutionExtension;
import org.pentaho.di.job.entries.job.JobEntryJob;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.job.entry.JobEntryInterface;

/**
 * A server run stays on the worker Tray chose. An entry set to run on another server or a cluster would send the
 * pipeline with its passwords there, so it doesn't start. Kettle looks for run configurations in this worker's own
 * settings, so only its built-in local one is allowed.
 */
@ExtensionPoint( id = "TrayServerRunEntry", extensionPointId = "JobBeforeJobEntryExecution",
  description = "Keeps runs of the Pentaho Server on this worker" )
public class TrayServerRunEntryExtensionPoint implements ExtensionPointInterface {

  static final String LOCAL = "Pentaho local";

  @Override
  public void callExtensionPoint( LogChannelInterface log, Object object ) throws KettleException {
    if ( !( object instanceof JobExecutionExtension next ) || next.jobEntryCopy == null
      || ServerRunRepository.ownerOf( next.job ) == null ) {
      return;
    }
    JobEntryInterface entry = next.jobEntryCopy.getEntry();
    if ( entry instanceof JobEntryTrans t ) {
      check( next.job, t.getName(), t.getRunConfiguration(), t.getRemoteSlaveServerName(), t.isClustering() );
    } else if ( entry instanceof JobEntryJob j ) {
      check( next.job, j.getName(), j.getRunConfiguration(), j.getRemoteSlaveServerName(), false );
    }
  }

  /** Like Kettle: with a run configuration, the entry's own server and cluster settings don't count. */
  private static void check( Job job, String name, String configuration, String server, boolean clustered )
    throws KettleException {
    String why = null;
    if ( !Utils.isEmpty( configuration ) ) {
      String real = job.environmentSubstitute( configuration );
      if ( !Utils.isEmpty( real ) && !LOCAL.equals( real ) ) {
        why = "the run configuration " + real;
      }
    } else if ( !Utils.isEmpty( server ) ) {
      why = "the server " + job.environmentSubstitute( server );
    } else if ( clustered ) {
      why = "a cluster";
    }
    if ( why != null ) {
      throw new KettleException( "The entry " + name + " is set to run on " + why + ". A run of the Pentaho Server stays "
        + "on the worker Tray gave it to; use the run configuration \"" + LOCAL + "\"" );
    }
  }
}
