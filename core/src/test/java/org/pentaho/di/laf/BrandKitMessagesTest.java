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

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.i18n.LAFMessageHandler;

/** CWBA-1501: a kit overlay can replace a product-name message with a {@code message.<key>} line. */
public class BrandKitMessagesTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path kit;

  @Before
  public void init() {
    kit = tmp.getRoot().toPath();
  }

  @After
  public void restore() {
    System.clearProperty( "org.pentaho.di.laf.alt" );
  }

  private PropertyHandler kit( String text ) throws Exception {
    File f = kit.resolve( "laf-overlay.properties" ).toFile();
    Files.writeString( f.toPath(), text );
    System.setProperty( "org.pentaho.di.laf.alt", f.getAbsolutePath() );
    return new OverlayPropertyHandler();
  }

  @Test
  public void aKitMessageReplacesTheBundleText() throws Exception {
    PropertyHandler h = kit( "message.Spoon.Application.Name=Acme Studio\n" );
    assertEquals( "Acme Studio", LAFMessageHandler.kitMessage( h, "Spoon.Application.Name" ) );
  }

  @Test
  public void otherKeysAreNotReplaced() throws Exception {
    PropertyHandler h = kit( "message.Spoon.Application.Name=Acme Studio\n" );
    assertNull( LAFMessageHandler.kitMessage( h, "Spoon.Warning.PreviewRelease.Message" ) );
  }

  @Test
  public void aBlankKitMessageIsIgnored() throws Exception {
    PropertyHandler h = kit( "message.Spoon.Application.Name=   \n" );
    assertNull( LAFMessageHandler.kitMessage( h, "Spoon.Application.Name" ) );
  }

  @Test
  public void parametersAreFilledIn() throws Exception {
    PropertyHandler h = kit( "message.Spoon.Title.Demo=Acme {0} of {1}\n" );
    assertEquals( "Acme 1 of 2", LAFMessageHandler.kitMessage( h, "Spoon.Title.Demo", "1", "2" ) );
  }
}
