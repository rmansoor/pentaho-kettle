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

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.exception.KettlePluginException;
import org.pentaho.di.core.gui.GUIOption;
import org.pentaho.di.core.util.Utils;

import static java.lang.System.getProperty;

/**
 * Plugins of this type can extend to capabilities of the PluginRegistry
 *
 * User: nbaker Date: 3/14/11
 */
@PluginMainClassType( PluginRegistryExtension.class )
@PluginExtraClassTypes( classTypes = { GUIOption.class } )
@PluginAnnotationType( RegistryPlugin.class )
public class PluginRegistryPluginType extends BasePluginType implements PluginTypeInterface {

  private static PluginRegistryPluginType INSTANCE = new PluginRegistryPluginType();

  public PluginRegistryPluginType() {
    super( RegistryPlugin.class, "Plugin Extensions", "Plugin Registry Extension Types" );
    populateFolders( "pluginRegistry" );
  }

  public static PluginRegistryPluginType getInstance() {
    return INSTANCE;
  }

  @Override
  protected String getXmlPluginFile() {
    // This property is set by the import-export.bat/sh command line script to disable this native resource file from
    // processing.
    if ( !Utils.isEmpty( getProperty( "pentaho.disable.karaf", "" ) ) ) {
      return "KettleFileDisabled.xmldisabledxyzabc";  //we return a file that does not exist to suppress exceptions.
    }
    return Const.XML_FILE_KETTLE_REGISTRY_EXTENSIONS;
  }

  @Override
  protected String getMainTag() {
    return "registry-extensions";
  }

  @Override
  protected String getSubTag() {
    return "registry-extension";
  }

  @Override
  protected String getPath() {
    return "./";
  }

  @Override
  protected boolean isReturn() {
    return true;
  }

  @Override
  protected void addExtraClasses( Map<Class<?>, String> classMap, Class<?> clazz, Annotation annotation ) {
    // To change body of implemented methods use File | Settings | File Templates.
  }

  private static class NativePlugin {
    final Class<?> clazz;
    final String id, name, desc;

    NativePlugin( Class<?> clazz, String id, String name, String desc ) {
      this.clazz = clazz;
      this.id = id;
      this.name = name;
      this.desc = desc;
    }
  }

  private static final List<NativePlugin> natives = new CopyOnWriteArrayList<>();

  /**
   * Registers a registry extension by its class, for tests and embedded uses where the class has no plugin folder and
   * is not listed in kettle-registry-extensions.xml. It is picked up the next time the registry initialises
   * ({@link PluginRegistry#init()}). Registering the same class again replaces the earlier entry.
   */
  public static void registerNative( Class<?> clazz, String id, String name, String desc ) {
    removeNative( clazz );
    natives.add( new NativePlugin( clazz, id, name, desc ) );
  }

  /** Removes a class added with {@link #registerNative}; for tests. */
  static void removeNative( Class<?> clazz ) {
    natives.removeIf( np -> np.clazz == clazz );
  }

  /**
   * Registers the extensions in kettle-registry-extensions.xml, as before, then the ones added with
   * {@link #registerNative} (CWDI-381: these used to be kept but never registered).
   */
  @Override
  protected void registerNatives() throws KettlePluginException {
    super.registerNatives();
    for ( NativePlugin np : natives ) {
      registry.registerPlugin( getClass(), new NativeExtensionPlugin( np ) );
    }
  }

  /**
   * A native extension loads from the class it was registered with, so a class from another class loader (a test, an
   * embedding application) loads too.
   */
  private static final class NativeExtensionPlugin extends Plugin implements ClassLoadingPluginInterface {
    private final Class<?> clazz;

    NativeExtensionPlugin( NativePlugin np ) {
      super( new String[] { np.id }, PluginRegistryPluginType.class, PluginRegistryExtension.class, "", np.name,
        np.desc, null, false, true, Collections.singletonMap( PluginRegistryExtension.class, np.clazz.getName() ),
        Collections.emptyList(), null, null );
      this.clazz = np.clazz;
    }

    @Override
    public <T> T loadClass( Class<T> pluginClass ) {
      if ( !pluginClass.isAssignableFrom( clazz ) ) {
        return null;
      }
      try {
        return pluginClass.cast( clazz.getDeclaredConstructor().newInstance() );
      } catch ( ReflectiveOperationException e ) {
        Throwable cause = e instanceof InvocationTargetException ? e.getCause() : e;
        throw new IllegalStateException( "Unable to create registry extension " + clazz.getName(), cause );
      }
    }

    @Override
    public ClassLoader getClassLoader() {
      return clazz.getClassLoader();
    }
  }

  @Override
  protected void registerXmlPlugins() throws KettlePluginException {
    // To change body of implemented methods use File | Settings | File Templates.
  }

  @Override
  protected String extractID( Annotation annotation ) {
    return ( (RegistryPlugin) annotation ).id();
  }

  @Override
  protected String extractName( Annotation annotation ) {
    return ( (RegistryPlugin) annotation ).name();
  }

  @Override
  protected String extractDesc( Annotation annotation ) {
    return ( (RegistryPlugin) annotation ).description();
  }

  @Override
  protected String extractCategory( Annotation annotation ) {
    return "";
  }

  @Override
  protected String extractImageFile( Annotation annotation ) {
    return "";
  }

  @Override
  protected boolean extractSeparateClassLoader( Annotation annotation ) {
    return false;
  }

  @Override
  protected String extractI18nPackageName( Annotation annotation ) {
    return null;
  }

  @Override
  protected String extractDocumentationUrl( Annotation annotation ) {
    return null;
  }

  @Override
  protected String extractCasesUrl( Annotation annotation ) {
    return null;
  }

  @Override
  protected String extractForumUrl( Annotation annotation ) {
    return null;
  }

  @Override
  protected String extractClassLoaderGroup( Annotation annotation ) {
    return ( (RegistryPlugin) annotation ).classLoaderGroup();
  }

  @Override
  protected String extractSuggestion( Annotation annotation ) {
    return null;
  }
}
