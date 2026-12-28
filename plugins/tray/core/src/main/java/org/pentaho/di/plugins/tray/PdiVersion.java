/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import java.net.JarURLConnection;
import java.net.URLConnection;
import java.util.function.Supplier;
import java.util.jar.Attributes;

import org.pentaho.di.version.BuildVersion;

/**
 * The Kettle version this worker reports to Tray (CWDI-344). Tray sends server runs only to workers of the server's
 * own Kettle line and can only tell that from this. When Kettle can't name its version ("Unknown"), the plugin's own
 * build version stands in: the plugin is built with the Kettle it runs in.
 */
final class PdiVersion {

  static final String UNKNOWN = "unknown";

  private PdiVersion() {
  }

  static String get() {
    return pick( () -> BuildVersion.getInstance().getVersion(), PdiVersion::pluginVersion );
  }

  /** The plugin jar's Implementation-Version, from its package or else straight from its manifest. */
  static String pluginVersion() {
    Package p = PdiVersion.class.getPackage();
    if ( p != null && p.getImplementationVersion() != null ) {
      return p.getImplementationVersion();
    }
    try {
      URLConnection c = PdiVersion.class.getResource( "PdiVersion.class" ).openConnection();
      return c instanceof JarURLConnection && ( (JarURLConnection) c ).getManifest() != null
        ? ( (JarURLConnection) c ).getManifest().getMainAttributes().getValue( Attributes.Name.IMPLEMENTATION_VERSION )
        : null;
    } catch ( java.io.IOException | RuntimeException e ) {
      return null;
    }
  }

  static String pick( Supplier<String> kettle, Supplier<String> plugin ) {
    String v = known( kettle );
    if ( v == null ) {
      v = known( plugin );
    }
    return v == null ? UNKNOWN : v;
  }

  private static String known( Supplier<String> source ) {
    try {
      String v = source.get();
      return v == null || v.isBlank() || "unknown".equalsIgnoreCase( v.trim() ) ? null : v.trim();
    } catch ( RuntimeException | LinkageError e ) {
      return null;
    }
  }
}
