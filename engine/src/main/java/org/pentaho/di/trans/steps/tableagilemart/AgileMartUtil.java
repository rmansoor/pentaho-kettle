/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/


package org.pentaho.di.trans.steps.tableagilemart;

import org.pentaho.di.core.ProvidesDatabaseConnectionInformation;
import org.pentaho.di.core.logging.LogChannelInterface;

/**
 * Kept, without the Agile BI metadata registry, so that step plugins built against it still load (CWBA-1209). The
 * server ships the stock MonetDB Bulk Loader plugin, whose step creates one of these and calls
 * {@link #updateMetadata} after each load and truncate. It used to keep a row count in the metadata registry
 * (pentaho-registry, {@code ~/.kettle/registry.xml}), which nothing reads; now it does nothing.
 */
public class AgileMartUtil {

  private LogChannelInterface log;

  protected void setLog( LogChannelInterface value ) {
    this.log = value;
  }

  /** Does nothing: there is no metadata registry to update any more. */
  public void updateMetadata( ProvidesDatabaseConnectionInformation dpci, long rowCount ) {
    if ( log != null && log.isDebug() ) {
      log.logDebug( "AgileMartUtil.updateMetadata: no metadata registry, row count " + rowCount + " not recorded" );
    }
  }

}
