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



package org.pentaho.di.laf;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Properties;

public class OverlayProperties extends Properties implements PropertyHandler {

  private static final long serialVersionUID = 1L;
  private String name = null;

  public OverlayProperties( String file ) throws IOException {
    load( file );
  }

  @Override
  public boolean exists( String filename ) {
    try {
      return ( getURL( filename ) != null );
    } catch ( MalformedURLException e ) {
      return false;
    }
  }

  @Override
  public boolean loadProps( String filename ) {
    try {
      return load( filename );
    } catch ( IOException e ) {
      return false;
    }
  }

  private URL getURL( String filename ) throws MalformedURLException {
    URL url;
    File file = new File( filename );
    if ( file.exists() ) {
      url = file.toURI().toURL();
    } else {
      ClassLoader classLoader = getClass().getClassLoader();
      url = classLoader.getResource( filename );
    }
    return url;
  }

  /**
   * cleanse and reload the property file
   *
   * @param filename
   * @return
   * @throws IOException
   */
  public boolean load( String filename ) throws IOException {
    URL url = getURL( filename );
    if ( url == null ) {
      return false;
    }
    clear();
    load( url.openStream() );
    return true;
  }

  public String getName() {
    return name;
  }

  private static final String[] IMAGE_EXTENSIONS = { ".png", ".svg", ".ico", ".icns", ".jpg", ".jpeg", ".gif" };

  private static boolean isImagePath( String value ) {
    String v = value.toLowerCase();
    for ( String ext : IMAGE_EXTENSIONS ) {
      if ( v.endsWith( ext ) ) {
        return true;
      }
    }
    return false;
  }

  /**
   * Turns relative image paths into file URLs of the files next to the overlay (CWBA-1501). Values that are not image
   * paths, are absolute or URLs, or name a classpath resource or a file relative to the working directory stay as they
   * are. An image that is nowhere is removed, so the default image applies.
   */
  void resolveRelativeTo( File dir ) {
    for ( String key : stringPropertyNames() ) {
      String value = getProperty( key ).trim();
      if ( !isImagePath( value ) || value.contains( ":" ) || new File( value ).isAbsolute() ) {
        continue;
      }
      File inKit = new File( dir, value );
      if ( inKit.isFile() ) {
        setProperty( key, inKit.toPath().toUri().toString() );
      } else if ( !new File( value ).isFile() && getClass().getClassLoader().getResource( value ) == null ) {
        System.err.println( "Look-and-feel overlay: image not found, the default is used: " + key + "=" + value );
        remove( key );
      }
    }
  }
}
