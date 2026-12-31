/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** CWDI-636: the worker bundled with the server names its command line's jars and its own plugin folder. */
public class PdiPluginsCliTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void withoutSettingsItIsThisPdisLibAndPlugins() {
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of(), List.of() );
    assertNull( cli.problem() );
    List<String> cmd = cli.command( List.of( "list" ) );
    assertTrue( cmd.get( 2 ), cmd.get( 2 ).endsWith( "lib" + File.separator + "*" ) );
    assertTrue( cmd.get( 5 ), cmd.get( 5 ).endsWith( "plugins" ) );
  }

  @Test
  public void theBundledWorkerNamesItsJarsAndItsOwnPluginFolder() throws Exception {
    Path lib = tmp.newFolder( "worker-lib" ).toPath();
    Path server = tmp.newFolder( "server-lib" ).toPath();
    Path plugins = tmp.newFolder( "worker-plugins" ).toPath();
    String cp = server + File.separator + "*" + File.pathSeparator + lib + File.separator + "*";
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of( PdiPluginsCli.CLASSPATH_ENV, cp, PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( "/opt/server/system/kettle/plugins", plugins.toString() ) );
    assertNull( cli.problem() );
    assertFalse( "no command line jar yet", cli.available() );
    Files.createFile( lib.resolve( "helix-plugins-cli-1.2.0.jar" ) );
    assertTrue( cli.available() );
    List<String> cmd = cli.command( List.of( "list" ) );
    assertEquals( cp, cmd.get( 2 ) );
    assertEquals( List.of( PdiPluginsCli.MAIN, "--pdi", plugins.toString(), "list", "--json" ), cmd.subList( 3, 8 ) );
  }

  @Test
  public void aJarNamedOnTheClassPathCounts() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    Path plugins = tmp.newFolder( "p" ).toPath();
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( plugins.toString() ) );
    assertTrue( cli.available() );
  }

  @Test
  public void aFolderKettleDoesNotLoadPluginsFromTurnsSyncOff() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    Path plugins = tmp.newFolder( "elsewhere" ).toPath();
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( "/opt/server/system/kettle/plugins" ) );
    assertTrue( cli.problem(), cli.problem().contains( "KETTLE_PLUGIN_BASE_FOLDERS" ) );
    assertFalse( "staged changes would never apply", cli.available() );
  }

  @Test
  public void aRelativeFolderTurnsSyncOff() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      "worker-plugins" ), List.of( "worker-plugins" ) );
    assertTrue( cli.problem(), cli.problem().contains( "absolute" ) );
    assertFalse( cli.available() );
  }
}
