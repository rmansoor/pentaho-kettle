/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 *******************************************************************************
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 ******************************************************************************/

package org.pentaho.di.core.plugins;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.logging.LogChannelInterface;

public class StagedPluginChangesTest {

  /** Stands in for helix-plugin-core's KettleStartup. */
  public static final class FakeStartup {
    static final List<String> CALLS = new ArrayList<>();
    static String[] answer = new String[ 0 ];
    static RuntimeException fail;

    public static String[] applyPdi( String pluginsFolder, String dotKettle ) {
      CALLS.add( pluginsFolder + "|" + dotKettle );
      if ( fail != null ) {
        throw fail;
      }
      return answer;
    }
  }

  static final String FAKE = FakeStartup.class.getName();

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  LogChannelInterface log;
  Path plugins;

  @Before
  public void setUp() throws Exception {
    FakeStartup.CALLS.clear();
    FakeStartup.answer = new String[ 0 ];
    FakeStartup.fail = null;
    log = mock( LogChannelInterface.class );
    plugins = tmp.newFolder( "plugins" ).toPath();
  }

  @Test
  public void nothingStagedLoadsNothing() {
    StagedPluginChanges.apply( Arrays.asList( plugins.toString(), tmp.getRoot() + "/missing", "zip://x.zip" ),
      "/k", "no.such.Class", log );
    verify( log, never() ).logError( anyString() );
    assertTrue( FakeStartup.CALLS.isEmpty() );
  }

  @Test
  public void eachFolderWithStagedChangesIsAppliedOnceAndLinesAreLogged() throws Exception {
    Files.createDirectories( plugins.resolve( ".plugin-manager" ) );
    FakeStartup.answer = new String[] { "INFO Plugin Manager: applied install cdc 1.0.0",
      "ERROR Plugin Manager: could not apply upgrade x" };
    String sameFolderOtherName = plugins.getParent().resolve( "./plugins/../plugins" ).toString();
    StagedPluginChanges.apply( Arrays.asList( plugins.toString(), sameFolderOtherName ), "/home/u/.kettle", FAKE,
      log );
    assertEquals( Collections.singletonList( plugins.toRealPath() + "|/home/u/.kettle" ), FakeStartup.CALLS );
    verify( log ).logBasic( "Plugin Manager: applied install cdc 1.0.0" );
    verify( log ).logError( "Plugin Manager: could not apply upgrade x" );
  }

  @Test
  public void withoutTheLibraryItSaysSoAndGoesOn() throws Exception {
    Files.createDirectories( plugins.resolve( ".plugin-manager" ) );
    StagedPluginChanges.apply( Collections.singletonList( plugins.toString() ), null, "no.such.Class", log );
    verify( log ).logError( contains( "helix-plugin-core is not in lib/" ) );
  }

  @Test
  public void aFailureInTheLibraryIsLoggedNotThrown() throws Exception {
    Files.createDirectories( plugins.resolve( ".plugin-manager" ) );
    FakeStartup.fail = new IllegalStateException( "boom" );
    StagedPluginChanges.apply( Collections.singletonList( plugins.toString() ), null, FAKE, log );
    verify( log ).logError( contains( "were not applied" ), any( Throwable.class ) );
  }

  @Test
  public void baseFoldersFollowTheProperty() {
    String before = System.getProperty( "KETTLE_PLUGIN_BASE_FOLDERS" );
    try {
      System.setProperty( "KETTLE_PLUGIN_BASE_FOLDERS", " a , ,b" );
      assertEquals( Arrays.asList( "a", "b" ), StagedPluginChanges.baseFolders() );
    } finally {
      if ( before == null ) {
        System.clearProperty( "KETTLE_PLUGIN_BASE_FOLDERS" );
      } else {
        System.setProperty( "KETTLE_PLUGIN_BASE_FOLDERS", before );
      }
    }
  }
}
