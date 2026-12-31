/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.plugins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.plugins.PluginTypeInterface;

/**
 * CWBA-885: a plugin's class loader has its plugin type's class loader as parent, and a native plugin is loaded by its
 * type's class loader. On a server whose kettle-engine (StepPluginType, BaseStep...) is in the Pipelines plugin, that
 * is the plugin's loader; kettle-core and the PluginRegistry stay in the web application.
 */
public class PluginParentLoaderTest {

  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  /** A class loader below this test's, as the Pipelines plugin's is below the web application's, with one class. */
  private URLClassLoader engineLoader() throws Exception {
    File dir = temp.newFolder( "engine" );
    File src = new File( temp.newFolder( "src" ), "engine/Engine.java" );
    assertTrue( src.getParentFile().mkdirs() );
    Files.write( src.toPath(), "package engine; public class Engine { }".getBytes( StandardCharsets.UTF_8 ) );
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    assertEquals( 0, javac.run( null, null, null, "-d", dir.getAbsolutePath(), src.getAbsolutePath() ) );
    return new URLClassLoader( new URL[] { dir.toURI().toURL() }, getClass().getClassLoader() );
  }

  /** A plugin type class defined by {@code loader}, as StepPluginType is defined by the Pipelines plugin's. */
  @SuppressWarnings( "unchecked" )
  private static Class<? extends PluginTypeInterface> typeIn( ClassLoader loader ) {
    return (Class<? extends PluginTypeInterface>) Proxy.newProxyInstance( loader,
      new Class<?>[] { PluginTypeInterface.class }, ( proxy, method, args ) -> null ).getClass();
  }

  @SuppressWarnings( { "unchecked", "rawtypes" } )
  private static PluginInterface plugin( Class<? extends PluginTypeInterface> type, boolean nativePlugin ) {
    PluginInterface plugin = mock( PluginInterface.class );
    when( plugin.getPluginType() ).thenReturn( (Class) type );
    when( plugin.isNativePlugin() ).thenReturn( nativePlugin );
    when( plugin.getLibraries() ).thenReturn( Collections.emptyList() );
    when( plugin.getIds() ).thenReturn( new String[] { "CWBA885" } );
    when( plugin.getName() ).thenReturn( "CWBA-885 test plugin" );
    when( plugin.getDescription() ).thenReturn( "CWBA-885 test plugin" );
    when( plugin.isSeparateClassLoaderNeeded() ).thenReturn( true );
    return plugin;
  }

  @Test
  public void aPluginsClassLoaderHasItsTypesLoaderAsParent() throws Exception {
    URLClassLoader engine = engineLoader();
    ClassLoader loader = PluginRegistry.getInstance().getClassLoader( plugin( typeIn( engine ), false ) );
    assertSame( engine, loader.getParent() );
    // so the plugin sees the engine's classes, which the registry's own loader does not have
    assertSame( engine, loader.loadClass( "engine.Engine" ).getClassLoader() );
  }

  @Test
  public void aNativePluginIsLoadedByItsTypesLoader() throws Exception {
    URLClassLoader engine = engineLoader();
    PluginInterface plugin = plugin( typeIn( engine ), true );
    assertSame( engine, PluginRegistry.getInstance().getClassLoader( plugin ) );
    Class<?> engineClass = PluginRegistry.getInstance().getClass( plugin, "engine.Engine" );
    assertSame( engine, engineClass.getClassLoader() );
  }

  @Test
  public void withEverythingOnOneClassPathNothingChanges() throws Exception {
    Class<? extends PluginTypeInterface> type = typeIn( PluginRegistry.class.getClassLoader() );
    assertSame( PluginRegistry.class.getClassLoader(),
      PluginRegistry.getInstance().getClassLoader( plugin( type, false ) ).getParent() );
    assertSame( PluginRegistry.class.getClassLoader(), PluginRegistry.getInstance().getClassLoader( plugin( type, true ) ) );
  }
}
