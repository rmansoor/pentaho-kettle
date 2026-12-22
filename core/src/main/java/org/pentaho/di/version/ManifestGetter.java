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



package org.pentaho.di.version;

import java.net.JarURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.jar.Attributes;
import java.util.jar.Manifest;

public class ManifestGetter {
  public Manifest getManifest() throws Exception {
    Manifest manifest = manifestOf( getClass().getResource( BuildVersion.REFERENCE_FILE ) );
    if ( manifest == null || manifest.getMainAttributes().getValue( Attributes.Name.IMPLEMENTATION_VERSION ) == null ) {
      // CWDI-344: the engine (which holds the reference file) runs from a classes folder, as in a local build:
      // read the manifest of the jar this class came from (kettle-core) instead of reporting "Unknown".
      Manifest own = manifestOf( getClass().getResource( getClass().getSimpleName() + ".class" ) );
      if ( own != null ) {
        manifest = own;
      }
    }
    if ( manifest == null ) {
      throw new Exception( "Neither " + BuildVersion.REFERENCE_FILE + " nor kettle-core was loaded from a jar" );
    }
    return manifest;
  }

  /** The manifest of the jar {@code url} points into, or null when it isn't in a jar. */
  static Manifest manifestOf( URL url ) throws Exception {
    if ( url == null ) {
      return null;
    }
    URLConnection connection = url.openConnection();
    return connection instanceof JarURLConnection ? ( (JarURLConnection) connection ).getManifest() : null;
  }
}
