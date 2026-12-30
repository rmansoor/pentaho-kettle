/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.agilemart;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.ProvidesDatabaseConnectionInformation;
import org.pentaho.di.core.logging.LoggingObjectInterface;
import org.pentaho.di.junit.rules.RestorePDIEngineEnvironment;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.mock.StepMockHelper;

/**
 * CWBA-1209: the server ships the published (stock) monet-db-bulk-loader-plugins zip, not one built from this branch.
 * Its step must still load, be created and reach AgileMartUtil on this kettle-engine. The zip comes from the system
 * property {@code helix.monet.plugin.zip} (set by CI's server-jars build); without it the test is skipped.
 *
 * <p>The step's own updateMetadata calls happen after a load or a truncate, which need a MonetDB server, so the test
 * makes the same call on the step's own AgileMartUtil field, as the step does.
 */
public class StockMonetDbPluginLinksTest {

  private static final String STEP = "org.pentaho.di.trans.steps.monetdbbulkloader.MonetDBBulkLoader";
  private static final String META = "org.pentaho.di.trans.steps.monetdbbulkloader.MonetDBBulkLoaderMeta";
  private static final String AGILE_MART = "org.pentaho.di.trans.steps.tableagilemart.AgileMartUtil";
  private static final String DATA = "org.pentaho.di.trans.steps.monetdbbulkloader.MonetDBBulkLoaderData";

  @ClassRule public static RestorePDIEngineEnvironment env = new RestorePDIEngineEnvironment();

  @BeforeClass
  public static void initEnvironment() throws Exception {
    KettleEnvironment.init();
  }

  @Test
  @SuppressWarnings( { "unchecked", "rawtypes" } )
  public void thePublishedStepIsCreatedAndReachesAgileMartUtil() throws Exception {
    String zip = System.getProperty( "helix.monet.plugin.zip" );
    assumeTrue( "set helix.monet.plugin.zip to the published plugin zip", zip != null && !zip.isEmpty() );

    try ( URLClassLoader plugin = new URLClassLoader( jarsOf( new File( zip ) ), getClass().getClassLoader() ) ) {
      Class<?> stepClass = Class.forName( STEP, true, plugin );
      Class metaClass = Class.forName( META, true, plugin );
      Class dataClass = Class.forName( DATA, true, plugin );

      StepMockHelper helper = new StepMockHelper( "MonetDB Bulk Loader", metaClass, dataClass );
      try {
        when( helper.logChannelInterfaceFactory.create( any(), any( LoggingObjectInterface.class ) ) )
          .thenReturn( helper.logChannelInterface );
        Constructor<?> create = stepClass.getConstructor( StepMeta.class, StepDataInterface.class, int.class,
          TransMeta.class, Trans.class );
        Object step = create.newInstance( helper.stepMeta, helper.stepDataInterface, 0, helper.transMeta, helper.trans );

        Field util = stepClass.getDeclaredField( "util" );
        util.setAccessible( true );
        Object agileMart = util.get( step );
        assertNotNull( agileMart );
        // kettle-engine's class, not a copy in the plugin (by name, so this test builds without it too)
        assertEquals( AGILE_MART, agileMart.getClass().getName() );
        assertEquals( getClass().getClassLoader(), agileMart.getClass().getClassLoader() );

        Object meta = metaClass.getConstructor().newInstance();
        Method update = agileMart.getClass().getMethod( "updateMetadata", ProvidesDatabaseConnectionInformation.class,
          long.class );
        update.invoke( agileMart, meta, 42L );
        update.invoke( agileMart, meta, -1L );
      } finally {
        helper.cleanUp();
      }
    }
  }

  /** The zip's jars, copied out to a temporary folder. */
  private static URL[] jarsOf( File zip ) throws Exception {
    Path dir = Files.createTempDirectory( "helix-monet-plugin" );
    dir.toFile().deleteOnExit();
    List<URL> urls = new ArrayList<>();
    try ( ZipFile z = new ZipFile( zip ) ) {
      Enumeration<? extends ZipEntry> entries = z.entries();
      while ( entries.hasMoreElements() ) {
        ZipEntry e = entries.nextElement();
        if ( e.isDirectory() || !e.getName().endsWith( ".jar" ) || e.getName().contains( "-ui-" ) ) {
          continue;
        }
        Path out = dir.resolve( new File( e.getName() ).getName() );
        try ( InputStream in = z.getInputStream( e ) ) {
          Files.copy( in, out, StandardCopyOption.REPLACE_EXISTING );
        }
        out.toFile().deleteOnExit();
        urls.add( out.toUri().toURL() );
      }
    }
    assumeTrue( "no jar in " + zip, !urls.isEmpty() );
    return urls.toArray( new URL[ 0 ] );
  }
}
