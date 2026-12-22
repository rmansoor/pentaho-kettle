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

package org.pentaho.di.plugins.helixvfs;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.VfsProviders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The storage providers this plugin offers, found in the plugin's own class loader (PDI keeps each plugin in a loader of
 * its own, so the JDK's default lookup would not see them). Only the cloud stores are offered: the library's local
 * folder provider would give a connection the machine's disk.
 */
public final class StorageTypes {

  /** The types offered, in the order the connection dialog lists them. */
  public static final List<String> OFFERED = List.of( "s3", "azure", "gcs" );

  private static final Map<String, VfsProvider> PROVIDERS = new ConcurrentHashMap<>();

  private StorageTypes() {
  }

  /** Loads the offered providers from {@code loader}; called once when PDI starts. */
  static synchronized void load( ClassLoader loader ) {
    for ( VfsProvider p : VfsProviders.load( loader ) ) {
      if ( OFFERED.contains( p.type() ) ) {
        PROVIDERS.put( p.type(), p );
      }
    }
  }

  /** For tests: offer exactly these providers. */
  static synchronized void use( VfsProvider... providers ) {
    PROVIDERS.clear();
    for ( VfsProvider p : providers ) {
      PROVIDERS.put( p.type(), p );
    }
  }

  public static Optional<VfsProvider> of( String type ) {
    return Optional.ofNullable( type == null ? null : PROVIDERS.get( type ) );
  }

  /** The providers offered, in {@link #OFFERED} order (then any others a test gave). */
  public static List<VfsProvider> all() {
    List<VfsProvider> out = new ArrayList<>();
    for ( String t : OFFERED ) {
      of( t ).ifPresent( out::add );
    }
    Set<String> types = PROVIDERS.keySet();
    for ( String t : types ) {
      if ( !OFFERED.contains( t ) ) {
        out.add( PROVIDERS.get( t ) );
      }
    }
    return out;
  }
}
