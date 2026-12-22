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
