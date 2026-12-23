/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.extension.ExtensionPointHandler;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.variables.Variables;

/**
 * A pipeline names connector types this worker lacks (CWBA-802): before the run fails, whatever implements the
 * extension point {@value #EXTENSION_POINT} (helix-connectors-kettle) fetches them from the Helix server that sent the
 * run, with the run's grant, and the pipeline is loaded once more. Without such a plugin, or when a type can't be had,
 * the run fails with a reason that names the types.
 */
final class MissingConnectors {

  static final String EXTENSION_POINT = "HelixConnectorTypesMissing";
  /** Words of helix-connectors-kettle for a plugin the server turned off or is removing. */
  static final String NOT_IN_USE = "its plugin is turned off or removed on the server";

  private static final LogChannelInterface LOG = new LogChannel( "Tray run" );

  /** Loads a pipeline; the load may run twice. */
  interface Load<T> {
    T load() throws KettleException;
  }

  /** Asks for the types; tests replace it. */
  interface Fetcher {
    /** Type to why it can't be had; empty when every type is there now. Null when nothing can fetch. */
    Map<String, String> fetch( List<String> types, Map<String, String> runVariables ) throws KettleException;
  }

  static final Fetcher BY_EXTENSION_POINT = MissingConnectors::byExtensionPoint;
  static volatile Fetcher fetcher = BY_EXTENSION_POINT;

  private MissingConnectors() {
  }

  /**
   * {@code load}, and when it fails for connector types this worker lacks, the same load again once they were fetched.
   *
   * @param from         where the pipeline comes from, for {@link RunCannotStart#ofLoad}
   * @param runVariables the run's variables, which carry its grant
   */
  static <T> T load( Load<T> load, RunCannotStart.Load from, Map<String, String> runVariables ) throws KettleException {
    try {
      return load.load();
    } catch ( KettleException e ) {
      KettleException mapped = RunCannotStart.ofLoad( e, from );
      if ( !( mapped instanceof RunCannotStart c ) || !RunCannotStart.CONNECTOR_OFF.equals( c.reason() ) ) {
        throw mapped;
      }
      Map<String, String> why = fetcher.fetch( c.types(), runVariables );
      if ( why == null ) {
        throw c;
      }
      if ( !why.isEmpty() ) {
        throw RunCannotStart.connectorsUnavailable( c.types(), why );
      }
      LOG.logBasic( "Connector type " + String.join( ", ", c.types() ) + " fetched from the run's server; loading the "
        + "pipeline again" );
      try {
        return load.load();
      } catch ( KettleException again ) {
        throw RunCannotStart.ofLoad( again, from );
      }
    }
  }

  @SuppressWarnings( "unchecked" )
  private static Map<String, String> byExtensionPoint( List<String> types, Map<String, String> runVariables )
    throws KettleException {
    Variables v = new Variables();
    if ( runVariables != null ) {
      runVariables.forEach( v::setVariable );
    }
    Map<String, Object> call = new HashMap<>();
    call.put( "types", List.copyOf( types ) );
    call.put( "variables", v );
    ExtensionPointHandler.callExtensionPoint( LOG, EXTENSION_POINT, call );
    if ( !( call.get( "loaded" ) instanceof List<?> loaded ) ) {
      return null; // no plugin answered
    }
    Map<String, String> why = new HashMap<>();
    if ( call.get( "reasons" ) instanceof Map<?, ?> reasons ) {
      reasons.forEach( ( k, val ) -> why.put( String.valueOf( k ), String.valueOf( val ) ) );
    }
    for ( String t : types ) {
      if ( !loaded.contains( t ) && !why.containsKey( t ) ) {
        why.put( t, "it couldn't be fetched" );
      }
    }
    return why;
  }
}
