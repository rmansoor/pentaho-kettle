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

package org.pentaho.di.version;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.io.FileOutputStream;
import java.net.URL;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** CWDI-344: the manifest is read only from jars; a classes folder gives none. */
public class ManifestGetterTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void aResourceInAJarGivesThatJarsManifest() throws Exception {
    Manifest m = new Manifest();
    m.getMainAttributes().put( Attributes.Name.MANIFEST_VERSION, "1.0" );
    m.getMainAttributes().put( Attributes.Name.IMPLEMENTATION_VERSION, "11.1.0.0-42" );
    File jar = tmp.newFile( "kettle-engine.jar" );
    try ( JarOutputStream out = new JarOutputStream( new FileOutputStream( jar ), m ) ) {
      out.putNextEntry( new JarEntry( "kettle-steps.xml" ) );
      out.write( "<steps/>".getBytes() );
      out.closeEntry();
    }
    URL url = new URL( "jar:" + jar.toURI() + "!/kettle-steps.xml" );
    Manifest read = ManifestGetter.manifestOf( url );
    assertEquals( "11.1.0.0-42", read.getMainAttributes().getValue( Attributes.Name.IMPLEMENTATION_VERSION ) );
  }

  @Test
  public void aResourceInAFolderGivesNoManifest() throws Exception {
    File f = tmp.newFile( "kettle-steps.xml" );
    assertNull( ManifestGetter.manifestOf( f.toURI().toURL() ) );
    assertNull( ManifestGetter.manifestOf( null ) );
  }
}
