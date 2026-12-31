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

  /** A kettle-core of 11.1, by its name (an empty file: no manifest to read). */
  private Path kettleCore() throws Exception {
    Path jar = tmp.getRoot().toPath().resolve( "kettle-core-11.1.0.0-SNAPSHOT.jar" );
    if ( !Files.exists( jar ) ) {
      Files.createFile( jar );
    }
    return jar;
  }

  private PdiPluginsCli cli( Map<String, String> env, List<String> baseFolders ) throws Exception {
    return PdiPluginsCli.of( env, baseFolders, kettleCore() );
  }

  /** A jar holding the command line's main class, as the server's plugin-manager/lib/helix-plugins.jar does. */
  private Path fatJar( String name ) throws Exception {
    Path jar = tmp.getRoot().toPath().resolve( name );
    try ( java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream( Files.newOutputStream( jar ) ) ) {
      out.putNextEntry( new java.util.jar.JarEntry( PdiPluginsCli.MAIN.replace( '.', '/' ) + ".class" ) );
      out.write( new byte[] { 1 } );
      out.closeEntry();
    }
    return jar;
  }

  @Test
  public void withoutSettingsItIsThisPdisLibAndPlugins() {
    PdiPluginsCli cli = PdiPluginsCli.of( Map.of(), List.of(), null );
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
    PdiPluginsCli cli = cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, cp, PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( "/opt/server/system/kettle/plugins", plugins.toString() ) );
    assertNull( cli.problem() );
    assertFalse( "no command line jar yet", cli.available() );
    Files.createFile( lib.resolve( "helix-plugins-cli-1.2.0.jar" ) );
    assertTrue( cli.available() );
    List<String> cmd = cli.command( List.of( "list" ) );
    assertEquals( cp, cmd.get( 2 ) );
    assertEquals( List.of( PdiPluginsCli.MAIN, "--pdi", plugins.toString(), "--kettle-line", "11.1", "list", "--json" ),
      cmd.subList( 3, 10 ) );
  }

  @Test
  public void aJarNamedOnTheClassPathCounts() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    Path plugins = tmp.newFolder( "p" ).toPath();
    PdiPluginsCli cli = cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( plugins.toString() ) );
    assertTrue( cli.available() );
  }

  @Test
  public void theServersPluginManagerJarCountsByItsMainClass() throws Exception {
    Path plugins = tmp.newFolder( "fat" ).toPath();
    Path server = fatJar( "helix-plugins.jar" );
    PdiPluginsCli cli = cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, server.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( plugins.toString() ) );
    assertTrue( cli.available() );
    assertEquals( server.toString(), cli.command( List.of( "list" ) ).get( 2 ) );
    Path other = tmp.newFile( "something-else.jar" ).toPath();
    assertFalse( "a jar without the command line", cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, other.toString(),
      PdiPluginsCli.FOLDER_ENV, plugins.toString() ), List.of( plugins.toString() ) ).available() );
  }

  @Test
  public void withoutAKettleLineSyncStaysOff() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    Path plugins = tmp.newFolder( "noline" ).toPath();
    Map<String, String> env = Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() );
    PdiPluginsCli fromFolder = PdiPluginsCli.of( env, List.of( plugins.toString() ), null );
    assertTrue( fromFolder.problem(), fromFolder.problem().contains( "Kettle line" ) );
    assertFalse( "offering sync, then refusing every PDI plugin, helps no one", fromFolder.available() );
    PdiPluginsCli unnamed = PdiPluginsCli.of( env, List.of( plugins.toString() ), tmp.newFile( "kettle.jar" ).toPath() );
    assertFalse( unnamed.available() );
  }

  @Test
  public void theKettleLineComesFromTheManifestThenTheName() throws Exception {
    Path crosswalk = tmp.getRoot().toPath().resolve( "kettle-core-2.1.0.jar" );
    java.util.jar.Manifest m = new java.util.jar.Manifest();
    m.getMainAttributes().put( java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0" );
    m.getMainAttributes().putValue( "Implementation-Upstream", "10.1" );
    try ( java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream( Files.newOutputStream( crosswalk ), m ) ) {
      out.putNextEntry( new java.util.jar.JarEntry( "x" ) );
      out.closeEntry();
    }
    assertEquals( "10.1", PdiPluginsCli.kettleLine( crosswalk ) );
    assertEquals( "9.4", PdiPluginsCli.kettleLine( tmp.newFile( "kettle-core-9.4.0.0-343.jar" ).toPath() ) );
    assertNull( PdiPluginsCli.kettleLine( tmp.newFile( "kettle-core-8.3.0.0-1.jar" ).toPath() ) );
  }

  @Test
  public void aFolderKettleDoesNotLoadPluginsFromTurnsSyncOff() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    Path plugins = tmp.newFolder( "elsewhere" ).toPath();
    PdiPluginsCli cli = cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      plugins.toString() ), List.of( "/opt/server/system/kettle/plugins" ) );
    assertTrue( cli.problem(), cli.problem().contains( "KETTLE_PLUGIN_BASE_FOLDERS" ) );
    assertFalse( "staged changes would never apply", cli.available() );
  }

  @Test
  public void aRelativeFolderTurnsSyncOff() throws Exception {
    Path jar = tmp.newFile( "helix-plugins-cli-1.2.0.jar" ).toPath();
    PdiPluginsCli cli = cli( Map.of( PdiPluginsCli.CLASSPATH_ENV, jar.toString(), PdiPluginsCli.FOLDER_ENV,
      "worker-plugins" ), List.of( "worker-plugins" ) );
    assertTrue( cli.problem(), cli.problem().contains( "absolute" ) );
    assertFalse( cli.available() );
  }
}
