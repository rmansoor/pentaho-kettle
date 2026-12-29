/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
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

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pentaho.di.core.plugins.PluginInterface;

/** CWDI-364: the installed plugins a worker reports to Tray. */
public class InstalledPluginsTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path plugins;
  private final List<String> warnings = new ArrayList<>();

  @Before
  public void setUp() throws Exception {
    plugins = tmp.newFolder( "plugins" ).toPath();
  }

  private PluginInterface plugin( String id, Path dir ) throws Exception {
    PluginInterface p = mock( PluginInterface.class );
    when( p.getIds() ).thenReturn( new String[] { id } );
    when( p.getPluginDirectory() ).thenReturn( dir == null ? null : dir.toUri().toURL() );
    return p;
  }

  private List<Map<String, Object>> report( Collection<PluginInterface> steps, Collection<PluginInterface> entries ) {
    return InstalledPlugins.report( List.of( plugins ), steps, entries, warnings::add );
  }

  private void state( String json ) throws Exception {
    Files.createDirectories( plugins.resolve( ".plugin-manager" ) );
    Files.write( plugins.resolve( ".plugin-manager/state.json" ), json.getBytes( StandardCharsets.UTF_8 ) );
  }

  private static void jar( Path file, String version ) throws Exception {
    Manifest mf = new Manifest();
    mf.getMainAttributes().put( Attributes.Name.MANIFEST_VERSION, "1.0" );
    if ( version != null ) {
      mf.getMainAttributes().put( Attributes.Name.IMPLEMENTATION_VERSION, version );
    }
    Files.createDirectories( file.getParent() );
    try ( OutputStream out = Files.newOutputStream( file ); JarOutputStream j = new JarOutputStream( out, mf ) ) {
      // the manifest is enough
    }
  }

  @Test
  public void pluginManagerInstallsAndPlainFoldersAreReported() throws Exception {
    state( "{\"version\":1,\"plugins\":{\"cdc-plugin\":{\"version\":\"1.2.0\",\"folder\":\"cdc\",\"sha256\":\"ab\"}},"
      + "\"history\":[]}" );
    Path cdc = Files.createDirectories( plugins.resolve( "cdc/steps" ) );
    Path json = Files.createDirectories( plugins.resolve( "kettle-json-plugin" ) );
    jar( json.resolve( "kettle-json-plugin-core.jar" ), "11.1.0.0-SNAPSHOT" );

    List<Map<String, Object>> r = report(
      List.of( plugin( "CdcOutput", cdc ), plugin( "CdcInput", cdc ), plugin( "JsonInput", json ),
        plugin( "TableInput", null ) ),
      List.of( plugin( "CdcWait", plugins.resolve( "cdc" ) ) ) );

    assertEquals( 2, r.size() );
    Map<String, Object> first = r.get( 0 );
    assertEquals( "cdc-plugin", first.get( "id" ) );
    assertEquals( "1.2.0", first.get( "version" ) );
    assertEquals( "plugin-manager", first.get( "source" ) );
    assertEquals( "plugins/cdc", first.get( "folder" ) );
    assertEquals( List.of( "CdcInput", "CdcOutput" ), first.get( "steps" ) );
    assertEquals( List.of( "CdcWait" ), first.get( "jobEntries" ) );
    Map<String, Object> second = r.get( 1 );
    assertEquals( "kettle-json-plugin", second.get( "id" ) );
    assertEquals( "11.1.0.0-SNAPSHOT", second.get( "version" ) );
    assertEquals( "folder", second.get( "source" ) );
    assertEquals( List.of( "JsonInput" ), second.get( "steps" ) );
    assertTrue( warnings.isEmpty() );
  }

  @Test
  public void foldersOfOtherPluginKindsAreReportedWithoutIds() throws Exception {
    // CWDI-417: the Tray plugin itself, a database type and a plugin with a step and a servlet
    Path tray = Files.createDirectories( plugins.resolve( "pentaho-tray-plugin" ) );
    jar( tray.resolve( "pentaho-tray-plugin-core.jar" ), "11.1.0.0-SNAPSHOT" );
    Path db = Files.createDirectories( plugins.resolve( "my-dialect/lib" ) );
    Path both = Files.createDirectories( plugins.resolve( "both-kinds" ) );
    List<Map<String, Object>> r = InstalledPlugins.report( List.of( plugins ), List.of( plugin( "BothStep", both ) ),
      List.of(), List.of( plugin( "TrayLifecycle", tray ), plugin( "MYDB", db ), plugin( "BothServlet", both ),
        plugin( "BuiltInDatabase", null ) ), warnings::add );
    assertEquals( 3, r.size() );
    assertEquals( "both-kinds", r.get( 0 ).get( "id" ) );
    assertEquals( "only steps and job entries carry ids", List.of( "BothStep" ), r.get( 0 ).get( "steps" ) );
    assertEquals( "my-dialect", r.get( 1 ).get( "id" ) );
    assertEquals( "folder", r.get( 1 ).get( "source" ) );
    assertEquals( "pentaho-tray-plugin", r.get( 2 ).get( "id" ) );
    assertEquals( "11.1.0.0-SNAPSHOT", r.get( 2 ).get( "version" ) );
    assertEquals( List.of(), r.get( 2 ).get( "steps" ) );
    assertTrue( warnings.isEmpty() );
  }

  @Test
  public void aPluginManagerInstallWithoutLoadedStepsIsStillReported() throws Exception {
    state( "{\"plugins\":{\"secrets-manager\":{\"version\":\"0.3.0\"}}}" );
    List<Map<String, Object>> r = report( List.of(), List.of() );
    assertEquals( 1, r.size() );
    assertEquals( "secrets-manager", r.get( 0 ).get( "id" ) );
    assertEquals( "plugins/secrets-manager", r.get( 0 ).get( "folder" ) );
  }

  @Test
  public void noStateAndNoPluginsIsAnEmptyList() throws Exception {
    assertEquals( List.of(), report( List.of(), List.of() ) );
    assertTrue( warnings.isEmpty() );
  }

  @Test
  public void aFolderWithoutAVersionHasNone() throws Exception {
    Path dir = Files.createDirectories( plugins.resolve( "plain" ) );
    jar( dir.resolve( "plain.jar" ), null );
    Map<String, Object> e = report( List.of( plugin( "Plain", dir ) ), List.of() ).get( 0 );
    assertFalse( e.containsKey( "version" ) );
  }

  @Test
  public void aMalformedStateFileIsNotReported() throws Exception {
    state( "{\"plugins\": [1, 2" );
    assertNull( report( List.of(), List.of() ) );
    assertEquals( 1, warnings.size() );
    assertTrue( warnings.get( 0 ), warnings.get( 0 ).contains( "state.json" ) );
  }

  @Test
  public void aStateFileOfTheWrongShapeIsNotReported() throws Exception {
    state( "{\"plugins\": [\"cdc\"]}" );
    assertNull( report( List.of(), List.of() ) );
    state( "[]" );
    assertNull( report( List.of(), List.of() ) );
    assertEquals( 2, warnings.size() );
  }

  @Test
  public void aHugeStateFileIsNotRead() throws Exception {
    StringBuilder big = new StringBuilder( "{\"plugins\":{},\"history\":[" );
    while ( big.length() <= InstalledPlugins.MAX_STATE_BYTES ) {
      big.append( "{\"at\":\"2026-12-22T00:00:00Z\",\"id\":\"x\"}," );
    }
    big.append( "{}]}" );
    state( big.toString() );
    assertNull( report( List.of(), List.of() ) );
    assertTrue( warnings.get( 0 ), warnings.get( 0 ).contains( "bytes" ) );
  }

  @Test
  public void listsAreCutToTraysLimits() throws Exception {
    List<PluginInterface> steps = new ArrayList<>();
    for ( int i = 0; i < 300; i++ ) {
      Path dir = Files.createDirectories( plugins.resolve( String.format( "p%03d", i ) ) );
      steps.add( plugin( "S" + i, dir ) );
    }
    Path many = plugins.resolve( "p000" );
    for ( int i = 0; i < 200; i++ ) {
      steps.add( plugin( String.format( "Many%03d", i ), many ) );
    }
    steps.add( plugin( "X".repeat( 129 ), many ) );
    List<Map<String, Object>> r = report( steps, List.of() );
    assertEquals( InstalledPlugins.MAX_PLUGINS, r.size() );
    assertEquals( InstalledPlugins.MAX_IDS, ( (List<?>) r.get( 0 ).get( "steps" ) ).size() );
    assertEquals( 1, warnings.size() );
  }

  @Test
  public void aStateIdTooLongIsLeftOut() throws Exception {
    state( "{\"plugins\":{\"" + "y".repeat( 129 ) + "\":{\"version\":\"1\"}}}" );
    assertEquals( List.of(), report( List.of(), List.of() ) );
  }

  @Test
  public void pluginsOutsideTheBaseFoldersAreNotReported() throws Exception {
    Path elsewhere = tmp.newFolder( "elsewhere" ).toPath();
    assertEquals( List.of(), report( List.of( plugin( "Odd", elsewhere ) ), List.of() ) );
  }
}
