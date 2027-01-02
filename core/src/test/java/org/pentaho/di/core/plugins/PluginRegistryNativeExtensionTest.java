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

package org.pentaho.di.core.plugins;

import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.junit.rules.RestorePDIEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * CWDI-381: registry extensions registered with {@link PluginRegistryPluginType#registerNative} load when the registry
 * initialises, and one extension that fails to load does not stop the others.
 */
public class PluginRegistryNativeExtensionTest {
  @ClassRule public static RestorePDIEnvironment env = new RestorePDIEnvironment();

  /** Object whose plugin id only the native test extension knows. */
  static final class Marker {
  }

  public static class GoodExtension implements PluginRegistryExtension {
    static volatile int inits;

    @Override
    public void init( PluginRegistry registry ) {
      inits++;
    }

    @Override
    public void searchForType( PluginTypeInterface pluginType ) {
    }

    @Override
    public String getPluginId( Class<? extends PluginTypeInterface> pluginType, Object pluginClass ) {
      return pluginClass instanceof Marker ? "cwdi381-from-extension" : null;
    }
  }

  /** Its constructor fails, like an extension whose class can't load. */
  public static class BrokenExtension implements PluginRegistryExtension {
    public BrokenExtension() {
      throw new IllegalStateException( "CWDI-381 test: this extension cannot load" );
    }

    @Override
    public void init( PluginRegistry registry ) {
    }

    @Override
    public void searchForType( PluginTypeInterface pluginType ) {
    }

    @Override
    public String getPluginId( Class<? extends PluginTypeInterface> pluginType, Object pluginClass ) {
      return null;
    }
  }

  /** Loads, but its init fails. */
  public static class FailingInitExtension extends GoodExtension {
    @Override
    public void init( PluginRegistry registry ) {
      throw new IllegalStateException( "CWDI-381 test: init fails" );
    }
  }

  @Before
  public void setUp() {
    if ( !KettleLogStore.isInitialized() ) {
      KettleLogStore.init();
    }
    GoodExtension.inits = 0;
    PluginRegistry.getInstance().reset();
  }

  @After
  public void tearDown() {
    PluginRegistryPluginType.removeNative( GoodExtension.class );
    PluginRegistryPluginType.removeNative( BrokenExtension.class );
    PluginRegistryPluginType.removeNative( FailingInitExtension.class );
    PluginRegistry.getInstance().reset();
  }

  @Test
  public void nativeExtensionIsRegisteredAndUsed() throws Exception {
    PluginRegistryPluginType.registerNative( GoodExtension.class, "cwdi381-good", "CWDI-381 good", "test" );

    PluginRegistry.init();

    PluginRegistry registry = PluginRegistry.getInstance();
    PluginInterface plugin = registry.getPlugin( PluginRegistryPluginType.class, "cwdi381-good" );
    assertNotNull( "the native extension is a registered plugin", plugin );
    assertEquals( "CWDI-381 good", plugin.getName() );
    assertEquals( 1, GoodExtension.inits );
    assertEquals( "cwdi381-from-extension",
      registry.getPluginId( PluginRegistryPluginType.class, new Marker() ) );
  }

  @Test
  public void oneBrokenExtensionDoesNotStopTheOthers() throws Exception {
    // Plugins are kept sorted by name, so the broken ones come first.
    PluginRegistryPluginType.registerNative( BrokenExtension.class, "cwdi381-a-broken", "A broken", "test" );
    PluginRegistryPluginType.registerNative( FailingInitExtension.class, "cwdi381-b-init", "B init fails", "test" );
    PluginRegistryPluginType.registerNative( GoodExtension.class, "cwdi381-c-good", "C good", "test" );

    PluginRegistry.init();

    assertEquals( "the good extension still loaded", 1, GoodExtension.inits );
    assertEquals( "cwdi381-from-extension",
      PluginRegistry.getInstance().getPluginId( PluginRegistryPluginType.class, new Marker() ) );

    String logText =
      KettleLogStore.getAppender().getBuffer( PluginRegistry.log.getLogChannelId(), false ).toString();
    assertTrue( "the log names the broken class: " + logText, logText.contains( BrokenExtension.class.getName() ) );
    assertTrue( "the log names the failing init: " + logText,
      logText.contains( FailingInitExtension.class.getName() ) );
  }

  @Test
  public void registeringTheSameClassTwiceKeepsOneEntry() throws Exception {
    PluginRegistryPluginType.registerNative( GoodExtension.class, "cwdi381-good", "CWDI-381 good", "test" );
    PluginRegistryPluginType.registerNative( GoodExtension.class, "cwdi381-good", "CWDI-381 good", "test" );

    PluginRegistry.init();

    assertEquals( 1, GoodExtension.inits );
    assertTrue( PluginRegistry.getInstance().getPlugins( PluginRegistryPluginType.class ).stream()
      .filter( p -> p.matches( "cwdi381-good" ) ).count() == 1 );
  }
}
