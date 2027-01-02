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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

/**
 * CWBA-1501: a brand kit is a folder with a look-and-feel overlay file and the images next to it. Paths in the overlay
 * are relative to the file, so the kit can be unzipped anywhere.
 */
public class BrandKitOverlayTest {

  private static final String ALT = "org.pentaho.di.laf.alt";

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path kit;

  private String before;

  @Before
  public void remember() {
    kit = tmp.getRoot().toPath();
    before = System.getProperty( ALT );
  }

  @After
  public void restore() {
    if ( before == null ) {
      System.clearProperty( ALT );
    } else {
      System.setProperty( ALT, before );
    }
  }

  private File overlay( String text ) throws IOException {
    Files.createDirectories( kit.resolve( "images" ) );
    Files.write( kit.resolve( "images/splash.png" ), new byte[] { 1 } );
    Files.write( kit.resolve( "images/app.ico" ), new byte[] { 1 } );
    File f = kit.resolve( "laf-overlay.properties" ).toFile();
    Files.writeString( f.toPath(), text );
    System.setProperty( ALT, f.getAbsolutePath() );
    return f;
  }

  @Test
  public void relativeImagePathsAreResolvedAgainstTheOverlayFile() throws IOException {
    overlay( "splash_image=images/splash.png\nspoon_icon=images/app.ico\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( kit.resolve( "images/splash.png" ).toUri().toString(), h.getProperty( "splash_image" ) );
    assertEquals( kit.resolve( "images/app.ico" ).toUri().toString(), h.getProperty( "spoon_icon" ) );
  }

  @Test
  public void kitValueWinsOverTheDefaultAndOtherKeysKeepTheDefault() throws IOException {
    overlay( "splash_image=images/splash.png\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertTrue( h.getProperty( "splash_image" ).endsWith( "images/splash.png" ) );
    // from the default ui/laf.properties (a test copy is on this module's test classpath)
    assertEquals( "ui/images/spoon.ico", h.getProperty( "spoon_icon" ) );
  }

  @Test
  public void aMissingKitImageFallsBackToTheDefault() throws IOException {
    overlay( "splash_image=images/not-there.png\nspoon_icon=images/app.ico\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( "ui/images/kettle_splash.svg", h.getProperty( "splash_image" ) );
    assertTrue( h.getProperty( "spoon_icon" ).endsWith( "images/app.ico" ) );
  }

  @Test
  public void aClasspathImageInAnOverlayKeepsWorking() throws IOException {
    // an existing overlay may name a classpath resource; it must not be dropped or rewritten
    overlay( "splash_image=ui/images/kettle_splash.svg\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( "ui/images/kettle_splash.svg", h.getProperty( "splash_image" ) );
  }

  @Test
  public void valuesThatAreNotImagesAreNotTouchedEvenWhenAFileOfThatNameExists() throws IOException {
    Files.createDirectories( kit.resolve( ".kettle" ) );
    overlay( "userBaseDir=.kettle\nButton_Position=center\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( ".kettle", h.getProperty( "userBaseDir" ) );
    assertEquals( "center", h.getProperty( "Button_Position" ) );
  }

  @Test
  public void anAbsoluteOrUrlValueIsKept() throws IOException {
    overlay( "splash_image=file:///somewhere/else.png\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( "file:///somewhere/else.png", h.getProperty( "splash_image" ) );
  }

  @Test
  public void noKitMeansTheDefaults() {
    System.clearProperty( ALT );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( "ui/images/kettle_splash.svg", h.getProperty( "splash_image" ) );
    assertNull( h.getProperty( "message.Spoon.Application.Name" ) );
  }

  @Test
  public void aMissingOverlayFileLeavesTheDefaults() {
    System.setProperty( ALT, kit.resolve( "no-such.properties" ).toString() );
    PropertyHandler h = new OverlayPropertyHandler();
    assertEquals( "ui/images/kettle_splash.svg", h.getProperty( "splash_image" ) );
  }

  @Test
  public void theResolvedUrlOpensThroughTheSameVfsTheImageLoaderUses() throws Exception {
    overlay( "splash_image=images/splash.png\n" );
    PropertyHandler h = new OverlayPropertyHandler();
    try ( java.io.InputStream in = org.pentaho.di.core.vfs.KettleVFS.getInstance(
      org.pentaho.di.core.bowl.DefaultBowl.getInstance() ).getInputStream( h.getProperty( "splash_image" ) ) ) {
      assertEquals( 1, in.read() );
    }
  }
}
