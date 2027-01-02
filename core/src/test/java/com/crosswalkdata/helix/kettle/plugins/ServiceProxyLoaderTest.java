/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.plugins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.File;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.plugins.ClassLoadingPluginInterface;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.service.PluginServiceLoader;
import org.pentaho.di.core.service.ServiceProviderInterface;
import org.pentaho.di.core.service.ServiceProviderPluginType;

/**
 * CWBA-885: a service whose API is in a class loader below kettle-core's (on a server, an API in system/pipelines/lib,
 * such as the repository locator's) can be proxy-wrapped: the proxy is defined in the API's own loader, which
 * kettle-core's may not see.
 */
public class ServiceProxyLoaderTest {

  @Rule
  public TemporaryFolder temp = new TemporaryFolder();

  private PluginInterface plugin;

  @After
  public void remove() {
    if ( plugin != null ) {
      PluginRegistry.getInstance().removePlugin( ServiceProviderPluginType.class, plugin );
    }
  }

  private File source( String path, String code ) throws Exception {
    File src = new File( temp.getRoot(), "src/" + path );
    src.getParentFile().mkdirs();
    Files.write( src.toPath(), code.getBytes( StandardCharsets.UTF_8 ) );
    return src;
  }

  @Test
  @SuppressWarnings( { "unchecked", "rawtypes" } )
  public void aProxyWrappedServiceWhoseApiOnlyAChildLoaderHas() throws Exception {
    File out = temp.newFolder( "classes" );
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    assertEquals( 0, javac.run( null, null, null, "-d", out.getAbsolutePath(), "-cp", System.getProperty( "java.class.path" ),
      source( "api/Api.java", "package api; public interface Api { String hello(); }" ).getAbsolutePath(),
      source( "api/Impl.java", "package api; public class Impl implements Api,"
        + " org.pentaho.di.core.service.ServiceProviderInterface<Api> {"
        + " public String hello() { return \"hi\"; }"
        + " public boolean useProxyWrap() { return true; } }" ).getAbsolutePath() ) );
    URLClassLoader child = new URLClassLoader( new URL[] { out.toURI().toURL() }, getClass().getClassLoader() );
    Class<?> api = child.loadClass( "api.Api" );
    Class<?> impl = child.loadClass( "api.Impl" );

    plugin = mock( PluginInterface.class, withSettings().extraInterfaces( ClassLoadingPluginInterface.class ) );
    when( plugin.getIds() ).thenReturn( new String[] { "CWBA885ServiceProxy" } );
    when( plugin.getName() ).thenReturn( "CWBA-885 service proxy" );
    when( plugin.getPluginType() ).thenReturn( (Class) ServiceProviderPluginType.class );
    when( plugin.getMainType() ).thenReturn( (Class) ServiceProviderInterface.class );
    when( plugin.getClassMap() ).thenReturn( (Map) Collections.singletonMap( impl, "api.Impl" ) );
    when( ( (ClassLoadingPluginInterface) plugin ).loadClass( any() ) ).thenAnswer( i -> impl.newInstance() );
    when( ( (ClassLoadingPluginInterface) plugin ).getClassLoader() ).thenReturn( child );
    PluginRegistry.getInstance().registerPluginType( ServiceProviderPluginType.class );
    PluginRegistry.getInstance().registerPlugin( ServiceProviderPluginType.class, plugin );

    Collection<?> services = PluginServiceLoader.loadServices( api );
    assertEquals( 1, services.size() );
    Object service = services.iterator().next();
    assertTrue( Proxy.isProxyClass( service.getClass() ) );
    assertEquals( child, service.getClass().getClassLoader() );
    assertEquals( "hi", api.getMethod( "hello" ).invoke( service ) );
  }
}
