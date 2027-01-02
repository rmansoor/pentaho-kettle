/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.plugins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.NotePadMeta;
import org.pentaho.di.core.changed.ChangedFlag;
import org.pentaho.di.core.plugins.BaseFragmentType;

/**
 * CWBA-885: on a server, kettle-engine is in the Pipelines plugin's class loader and kettle-core in the web
 * application's. The same package in two loaders is two runtime packages, so kettle-engine's dialog fragment types
 * (org.pentaho.di.core.plugins, subclasses of kettle-core's BaseFragmentType) can only call its constructor because it
 * is protected. And the classes the web application's pentaho-metadata needs (ChangedFlag, NotePadMeta) are kettle-core's.
 */
public class SplitPackageFragmentTypeTest {

  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void aFragmentTypeInAnotherClassLoaderCanBeConstructed() throws Exception {
    File out = temp.newFolder( "classes" );
    File src = new File( temp.newFolder( "src" ), "org/pentaho/di/core/plugins/EngineFragmentType.java" );
    src.getParentFile().mkdirs();
    Files.write( src.toPath(), ( "package org.pentaho.di.core.plugins;\n"
      + "public class EngineFragmentType extends BaseFragmentType {\n"
      + "  public EngineFragmentType() {\n"
      + "    super( org.pentaho.di.core.extension.ExtensionPoint.class, \"CWBA885FRAGMENT\", \"CWBA-885 fragment\", DatabasePluginType.class );\n"
      + "  }\n"
      + "  protected String extractID( java.lang.annotation.Annotation a ) { return null; }\n"
      + "  protected String extractImageFile( java.lang.annotation.Annotation a ) { return null; }\n"
      + "  protected String extractDocumentationUrl( java.lang.annotation.Annotation a ) { return null; }\n"
      + "  protected String extractCasesUrl( java.lang.annotation.Annotation a ) { return null; }\n"
      + "  protected String extractForumUrl( java.lang.annotation.Annotation a ) { return null; }\n"
      + "  protected String extractSuggestion( java.lang.annotation.Annotation a ) { return null; }\n"
      + "}\n" ).getBytes( StandardCharsets.UTF_8 ) );
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    assertEquals( 0, javac.run( null, null, null, "-d", out.getAbsolutePath(), "-cp", System.getProperty( "java.class.path" ),
      src.getAbsolutePath() ) );

    // a child loader that defines the subclass itself, as the Pipelines plugin's defines kettle-engine's classes
    URLClassLoader engine = new URLClassLoader( new URL[] { out.toURI().toURL() }, getClass().getClassLoader() ) {
      @Override
      protected Class<?> loadClass( String name, boolean resolve ) throws ClassNotFoundException {
        if ( name.startsWith( "org.pentaho.di.core.plugins.EngineFragmentType" ) ) {
          synchronized ( getClassLoadingLock( name ) ) {
            Class<?> c = findLoadedClass( name );
            return c != null ? c : findClass( name );
          }
        }
        return super.loadClass( name, resolve );
      }
    };
    Class<?> type = engine.loadClass( "org.pentaho.di.core.plugins.EngineFragmentType" );
    assertSame( engine, type.getClassLoader() );
    assertNotSame( type.getClassLoader(), BaseFragmentType.class.getClassLoader() );
    Object fragment = type.getConstructor().newInstance(); // IllegalAccessError with a package-private constructor
    assertSame( type, fragment.getClass() );
  }

  @Test
  public void theClassesThatMetadataNeedsAreKettleCores() {
    ClassLoader core = BaseFragmentType.class.getClassLoader();
    assertSame( core, ChangedFlag.class.getClassLoader() );
    assertSame( core, NotePadMeta.class.getClassLoader() );
  }
}
