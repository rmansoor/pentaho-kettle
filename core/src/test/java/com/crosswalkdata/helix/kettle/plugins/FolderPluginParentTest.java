/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.plugins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.extension.ExtensionPointInterface;
import org.pentaho.di.core.extension.ExtensionPointPluginType;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.plugins.JarFileCache;
import org.pentaho.di.core.plugins.PluginFolder;
import org.pentaho.di.core.plugins.PluginFolderInterface;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;

/**
 * CWBA-885: {@link PluginRegistry#setFolderPluginParent} is the parent of every folder plugin's class loader, whatever
 * its type, so an extension point (a kettle-core type) in a server's Pipelines plugin folder sees the engine, which
 * only that plugin's loader has. Native plugins keep their type's loader. With {@link PluginRegistry#setScanPluginFolders}
 * off, types register only their native plugins.
 */
public class FolderPluginParentTest {

  private static final String EP_ID = "CWBA885FolderPlugin";

  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  private PluginFolderInterface addedFolder;

  /** A plugin that can't be registered is logged, as on a server. */
  @BeforeClass
  public static void logStore() {
    if ( !KettleLogStore.isInitialized() ) {
      KettleLogStore.init();
    }
  }

  @After
  public void reset() {
    PluginRegistry.setFolderPluginParent( null );
    PluginRegistry.setScanPluginFolders( true );
    if ( addedFolder != null ) {
      ExtensionPointPluginType.getInstance().getPluginFolders().remove( addedFolder );
    }
    PluginInterface plugin = PluginRegistry.getInstance().findPluginWithId( ExtensionPointPluginType.class, EP_ID );
    if ( plugin != null ) {
      PluginRegistry.getInstance().removePlugin( ExtensionPointPluginType.class, plugin );
    }
    JarFileCache.getInstance().clear();
  }

  private static void compile( File out, String classPath, File... sources ) {
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    String[] args = new String[ sources.length + 4 ];
    args[ 0 ] = "-d";
    args[ 1 ] = out.getAbsolutePath();
    args[ 2 ] = "-cp";
    args[ 3 ] = classPath;
    for ( int i = 0; i < sources.length; i++ ) {
      args[ i + 4 ] = sources[ i ].getAbsolutePath();
    }
    assertEquals( 0, javac.run( null, null, null, args ) );
  }

  private File source( String path, String code ) throws IOException {
    File src = new File( temp.getRoot(), "src/" + path );
    src.getParentFile().mkdirs();
    Files.write( src.toPath(), code.getBytes( StandardCharsets.UTF_8 ) );
    return src;
  }

  /** The engine: classes below this test's loader, as kettle-engine is in the Pipelines plugin's. */
  private File engineClasses() throws IOException {
    File dir = temp.newFolder( "engine" );
    compile( dir, System.getProperty( "java.class.path" ),
      source( "engine/EngineBase.java", "package engine; public class EngineBase { public String run() { return \"engine\"; } }" ) );
    return dir;
  }

  /** A plugin folder with one jar: an extension point whose class extends the engine's. */
  private File pluginFolder( File engine ) throws IOException {
    File classes = temp.newFolder( "plugin-classes" );
    compile( classes, System.getProperty( "java.class.path" ) + File.pathSeparator + engine.getAbsolutePath(),
      source( "plugin/EngineExtensionPoint.java", "package plugin;\n"
        + "@org.pentaho.di.core.extension.ExtensionPoint( id = \"" + EP_ID + "\", extensionPointId = \"CWBA885\", description = \"test\" )\n"
        + "public class EngineExtensionPoint extends engine.EngineBase implements org.pentaho.di.core.extension.ExtensionPointInterface {\n"
        + "  public void callExtensionPoint( org.pentaho.di.core.logging.LogChannelInterface log, Object o ) { }\n"
        + "}\n" ) );
    File folder = temp.newFolder( "plugins" );
    File jar = new File( new File( folder, "engine-extension-point" ), "engine-extension-point.jar" );
    jar.getParentFile().mkdirs();
    try ( JarOutputStream out = new JarOutputStream( new FileOutputStream( jar ) );
          Stream<Path> files = Files.walk( classes.toPath() ) ) {
      for ( Path p : (Iterable<Path>) files.filter( Files::isRegularFile )::iterator ) {
        out.putNextEntry( new JarEntry( classes.toPath().relativize( p ).toString().replace( File.separatorChar, '/' ) ) );
        out.write( Files.readAllBytes( p ) );
        out.closeEntry();
      }
    }
    return folder;
  }

  private void scan( File folder ) throws Exception {
    addedFolder = new PluginFolder( folder.getAbsolutePath(), false, true );
    ExtensionPointPluginType type = ExtensionPointPluginType.getInstance();
    type.getPluginFolders().add( addedFolder );
    PluginRegistry.getInstance().registerPluginType( ExtensionPointPluginType.class );
    JarFileCache.getInstance().clear();
    type.searchPlugins();
  }

  @Test
  public void aBaseTypeFolderPluginThatUsesTheEngineRegistersAndLoadsUnderTheFolderParent() throws Exception {
    File engine = engineClasses();
    File folder = pluginFolder( engine );
    URLClassLoader engineLoader = new URLClassLoader( new URL[] { engine.toURI().toURL() }, getClass().getClassLoader() );
    PluginRegistry.setFolderPluginParent( engineLoader );
    scan( folder );

    PluginInterface plugin = PluginRegistry.getInstance().findPluginWithId( ExtensionPointPluginType.class, EP_ID );
    assertNotNull( "the extension point registered", plugin );
    Object ep = PluginRegistry.getInstance().loadClass( plugin );
    assertTrue( ep instanceof ExtensionPointInterface );
    assertSame( engineLoader, ep.getClass().getSuperclass().getClassLoader() );
    assertEquals( "engine", ep.getClass().getMethod( "run" ).invoke( ep ) );
  }

  @Test
  public void withoutTheFolderParentTheSamePluginCannotSeeTheEngine() throws Exception {
    // as before CWBA-885: the parent is kettle-core's (this test's) loader, which has no engine
    scan( pluginFolder( engineClasses() ) );
    assertNull( PluginRegistry.getInstance().findPluginWithId( ExtensionPointPluginType.class, EP_ID ) );
  }

  @Test
  public void withTheScanOffNoFolderPluginIsRegistered() throws Exception {
    File engine = engineClasses();
    File folder = pluginFolder( engine );
    PluginRegistry.setFolderPluginParent(
      new URLClassLoader( new URL[] { engine.toURI().toURL() }, getClass().getClassLoader() ) );
    PluginRegistry.setScanPluginFolders( false );
    scan( folder );
    assertNull( PluginRegistry.getInstance().findPluginWithId( ExtensionPointPluginType.class, EP_ID ) );

    PluginRegistry.setScanPluginFolders( true );
    ExtensionPointPluginType.getInstance().searchPlugins();
    assertNotNull( PluginRegistry.getInstance().findPluginWithId( ExtensionPointPluginType.class, EP_ID ) );
  }

  @SuppressWarnings( { "unchecked", "rawtypes" } )
  private static PluginInterface plugin( boolean nativePlugin ) {
    PluginInterface plugin = mock( PluginInterface.class );
    when( plugin.getPluginType() ).thenReturn( (Class) ExtensionPointPluginType.class );
    when( plugin.isNativePlugin() ).thenReturn( nativePlugin );
    when( plugin.getLibraries() ).thenReturn( Collections.emptyList() );
    when( plugin.getIds() ).thenReturn( new String[] { "CWBA885-mock" } );
    when( plugin.getName() ).thenReturn( "CWBA-885 test plugin" );
    when( plugin.getDescription() ).thenReturn( "CWBA-885 test plugin" );
    when( plugin.isSeparateClassLoaderNeeded() ).thenReturn( true );
    return plugin;
  }

  @Test
  public void theFolderParentSetAndUnset() throws Exception {
    ClassLoader core = ExtensionPointPluginType.class.getClassLoader();
    ClassLoader engine = new URLClassLoader( new URL[ 0 ], core );
    assertSame( core, PluginRegistry.getInstance().getClassLoader( plugin( false ) ).getParent() );

    PluginRegistry.setFolderPluginParent( engine );
    assertSame( engine, PluginRegistry.getFolderPluginParent() );
    assertSame( engine, PluginRegistry.getInstance().getClassLoader( plugin( false ) ).getParent() );

    PluginRegistry.setFolderPluginParent( null );
    assertSame( core, PluginRegistry.getInstance().getClassLoader( plugin( false ) ).getParent() );
  }

  @Test
  public void nativePluginsKeepTheirTypesLoader() throws Exception {
    ClassLoader core = ExtensionPointPluginType.class.getClassLoader();
    PluginRegistry.setFolderPluginParent( new URLClassLoader( new URL[ 0 ], core ) );
    assertSame( core, PluginRegistry.getInstance().getClassLoader( plugin( true ) ) );
  }
}
