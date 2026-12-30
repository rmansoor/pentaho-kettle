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

package org.pentaho.di.ui.spoon.pluginmanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** The Plugin Manager window's model (CWDI-363) against a stand-in for the pdi-plugins command line. */
public class PluginManagerModelTest {

  /** Answers each command with a canned result and records what it was asked. */
  static final class Fake implements PdiPluginsRunner {
    final List<List<String>> calls = new ArrayList<>();
    final List<Result> answers = new ArrayList<>();
    String tokenSeen;
    String tokenMode;
    Path tokenFile;

    Fake answer( int code, String stdout ) {
      answers.add( new Result( code, stdout, "", false, false ) );
      return this;
    }

    @Override
    public Result run( List<String> args, Duration timeout, Cancel cancel ) throws IOException {
      calls.add( args );
      int i = args.indexOf( "--token-file" );
      if ( i >= 0 ) {
        tokenFile = Path.of( args.get( i + 1 ) );
        tokenSeen = Files.readString( tokenFile );
        try {
          tokenMode = PosixFilePermissions.toString( Files.getPosixFilePermissions( tokenFile ) );
        } catch ( UnsupportedOperationException e ) {
          tokenMode = "rw-------";
        }
      }
      return answers.remove( 0 );
    }
  }

  static final String LIST = "{\"plugins\":["
    + "{\"folder\":\"cdc-plugin\",\"id\":\"cdc-plugin\",\"name\":\"CDC\",\"version\":\"1.2.0\",\"license\":\"pdi.cdc\",\"managed\":true},"
    + "{\"folder\":\"tools\",\"id\":\"tools\",\"name\":\"Tools\",\"version\":\"1.0.0\",\"license\":\"none\",\"managed\":true},"
    + "{\"folder\":\"kettle5-log4j-plugin\",\"managed\":false}],"
    + "\"pending\":[{\"id\":\"tools\",\"action\":\"upgrade\",\"version\":\"1.1.0\"}],\"exitCode\":0}";

  @Test
  public void theListHasEveryFolderTheLicenseStateAndTheWaitingChanges() throws Exception {
    Fake f = new Fake().answer( 0, LIST );
    PluginManagerModel m = new PluginManagerModel( f, id -> "pdi.cdc".equals( id ) ? PluginLicenseStates.State.TRIAL : null );
    PluginManagerModel.Listing l = m.list( null );
    assertEquals( List.of( "list" ), f.calls.get( 0 ) );
    assertEquals( 3, l.plugins().size() );
    assertEquals( PluginLicenseStates.State.TRIAL, l.plugins().get( 0 ).licenseState() );
    assertEquals( PluginLicenseStates.State.NOT_NEEDED, l.plugins().get( 1 ).licenseState() );
    assertNull( "a folder the manager didn't install has no state", l.plugins().get( 2 ).licenseState() );
    assertFalse( l.plugins().get( 2 ).managed() );
    assertEquals( "upgrade", l.pending().get( 0 ).action() );
  }

  @Test
  public void withoutALicenseLibraryEveryLicensedPluginSaysSo() throws Exception {
    PluginLicenseStates none = PluginLicenseStates.find( new ClassLoader( null ) { } );
    PluginManagerModel.Listing l = new PluginManagerModel( new Fake().answer( 0, LIST ), none ).list( null );
    assertEquals( PluginLicenseStates.State.NO_LICENSING, l.plugins().get( 0 ).licenseState() );
    assertEquals( PluginLicenseStates.State.NOT_NEEDED, l.plugins().get( 1 ).licenseState() );
  }

  @Test
  public void theCatalogFromAMirrorWithItsAgeUpdatesAndWhatCantRunHere() throws Exception {
    Fake f = new Fake().answer( 0, "{\"mirror\":\"https://intranet.example/m\",\"catalogAgeDays\":9,"
      + "\"warnings\":[\"The plugin catalog was generated 9 days ago\"],"
      + "\"available\":[{\"id\":\"rest-api\",\"name\":\"REST\",\"installed\":null,\"version\":\"2.0.0-rc.1\",\"channel\":\"beta\"}],"
      + "\"updates\":[{\"id\":\"cdc-plugin\",\"name\":\"CDC\",\"installed\":\"1.2.0\",\"version\":\"1.3.0\",\"channel\":\"stable\","
      + "\"newerVersion\":\"2.0.0\",\"newerNotHere\":[\"needs Kettle 11.1\"]}]}" );
    PluginManagerModel.Catalog c = new PluginManagerModel( f, null ).catalog( true, null );
    assertEquals( List.of( "available", "--beta" ), f.calls.get( 0 ) );
    assertTrue( c.linked() );
    assertEquals( "mirror", c.source() );
    assertEquals( "https://intranet.example/m", c.address() );
    assertEquals( Long.valueOf( 9 ), c.ageDays() );
    assertEquals( 1, c.warnings().size() );
    assertTrue( c.available().get( 0 ).beta() );
    assertEquals( "needs Kettle 11.1", c.updates().get( 0 ).newerNotHere() );
    assertNull( c.problem() );
  }

  @Test
  public void notLinkedShowsTheLinkFormAndARefusedCatalogShowsWhy() throws Exception {
    Fake f = new Fake().answer( 1, "{\"error\":\"This installation isn't linked to the portal: run link ...\"}" )
      .answer( 5, "{\"refusals\":[{\"reason\":\"SIGNATURE\",\"message\":\"This plugin catalog was generated at X, before the one this installation already read (Y).\"}]}" );
    PluginManagerModel m = new PluginManagerModel( f, null );
    PluginManagerModel.Catalog c = m.catalog( false, null );
    assertFalse( c.linked() );
    assertNull( c.problem() );
    c = m.catalog( false, null );
    assertTrue( c.linked() );
    assertTrue( c.problem(), c.problem().contains( "before the one this installation already read" ) );
  }

  @Test
  public void installsAreStagedWithYesAndARefusalIsTheCommandLinesMessage() throws Exception {
    Fake f = new Fake().answer( 3, "{\"version\":\"1.3.0\"}" )
      .answer( 5, "{\"refusals\":[{\"reason\":\"BAD_CHECKSUM\",\"message\":\"isn't the package the catalog names\"}]}" )
      .answer( 3, "{}" );
    PluginManagerModel m = new PluginManagerModel( f, null );
    PluginManagerModel.Outcome o = m.installFromCatalog( new PluginManagerModel.Offer( "cdc-plugin", "CDC", "1.2.0",
      "1.3.0", "stable", null, null ), null );
    assertTrue( o.ok() );
    assertEquals( List.of( "upgrade", "cdc-plugin@1.3.0", "--yes" ), f.calls.get( 0 ) );
    o = m.installFromCatalog( new PluginManagerModel.Offer( "rest-api", "REST", null, "2.0.0-rc.1", "beta", null, null ),
      null );
    assertFalse( o.ok() );
    assertEquals( List.of( "install", "rest-api@2.0.0-rc.1", "--yes", "--beta" ), f.calls.get( 1 ) );
    assertEquals( "isn't the package the catalog names", o.message() );
    Path pkg = Path.of( "/tmp/x/cdc-plugin-1.3.0.hpk" );
    assertTrue( m.installFile( pkg, false, null ).ok() );
    assertEquals( List.of( "install", pkg.toAbsolutePath().toString(), "--yes" ), f.calls.get( 2 ) );
  }

  @Test
  public void anIdOrVersionThatIsntOneIsNeverPassedOn() throws Exception {
    Fake f = new Fake();
    PluginManagerModel m = new PluginManagerModel( f, null );
    assertFalse( m.installFromCatalog( new PluginManagerModel.Offer( "--server", "x", null, "1.0.0", "stable", null,
      null ), null ).ok() );
    assertFalse( m.installFromCatalog( new PluginManagerModel.Offer( "cdc-plugin", "x", null, "1.0.0 --yes", "stable",
      null, null ), null ).ok() );
    assertFalse( m.cancel( "../etc", null ).ok() );
    assertTrue( f.calls.isEmpty() );
  }

  @Test
  public void theTokenGoesInAnOwnerOnlyFileThatIsDeletedEvenWhenLinkingFails() throws Exception {
    Fake f = new Fake().answer( 1, "{\"error\":\"That isn't a portal API token\"}" ).answer( 0, "{}" );
    PluginManagerModel m = new PluginManagerModel( f, null );
    char[] token = "pdil_secret ".toCharArray();
    PluginManagerModel.Outcome o = m.link( "https://licensing.example", token, null );
    assertFalse( o.ok() );
    assertEquals( "That isn't a portal API token", o.message() );
    assertEquals( "pdil_secret", f.tokenSeen );
    assertEquals( "rw-------", f.tokenMode );
    assertFalse( "deleted after a failure", Files.exists( f.tokenFile ) );
    assertFalse( Files.exists( f.tokenFile.getParent() ) );
    assertFalse( "never on the command line", f.calls.get( 0 ).toString().contains( "pdil_secret" ) );
    for ( char ch : token ) {
      assertEquals( '\0', ch );
    }
    assertTrue( m.link( "https://licensing.example", "pdil_x".toCharArray(), null ).ok() );
    assertFalse( Files.exists( f.tokenFile ) );
  }

  @Test
  public void aTimeoutOrCancelSaysSoAndStderrIsShownWhenThereIsNoJson() throws Exception {
    PdiPluginsRunner slow = ( a, t, c ) -> new PdiPluginsRunner.Result( -1, "", "", true, false );
    assertTrue( new PluginManagerModel( slow, null ).cancel( "tools", null ).message().contains( "didn't answer in time" ) );
    PdiPluginsRunner stopped = ( a, t, c ) -> new PdiPluginsRunner.Result( -1, "", "", false, true );
    assertEquals( "Cancelled.", new PluginManagerModel( stopped, null ).cancel( "tools", null ).message() );
    PdiPluginsRunner broken = ( a, t, c ) -> new PdiPluginsRunner.Result( 1, "not json",
      "Exception in thread main\njava.lang.UnsupportedClassVersionError: bad\n", false, false );
    assertEquals( "java.lang.UnsupportedClassVersionError: bad",
      new PluginManagerModel( broken, null ).cancel( "tools", null ).message() );
  }

  @Test
  public void theCommandRunsJavaWithoutAShellOnThisPdisLibAndPlugins() {
    PdiPluginsRunner.Local r = new PdiPluginsRunner.Local( Path.of( "/opt/jdk/bin/java" ), Path.of( "/opt/di/lib" ),
      Path.of( "/opt/di/plugins" ) );
    List<String> cmd = r.command( List.of( "install", "a b; rm -rf /", "--yes" ) );
    assertEquals( List.of( "/opt/jdk/bin/java", "-cp", "/opt/di/lib" + java.io.File.separator + "*",
      PdiPluginsRunner.MAIN, "--pdi", "/opt/di/plugins", "install", "a b; rm -rf /", "--yes", "--json" ), cmd );
  }

  @Test
  public void aRealChildProcessIsTimedOutAndCancelled() throws Exception {
    // the runner's own waiting, with a child that never ends: this JVM's java, sleeping
    Path java = Path.of( System.getProperty( "java.home" ), "bin", "java" );
    Path dir = Files.createTempDirectory( "pm-runner" );
    Path src = dir.resolve( "Sleep.java" );
    Files.writeString( src, "public class Sleep { public static void main( String[] a ) throws Exception {"
      + " System.out.println( \"{}\" ); Thread.sleep( 60000 ); } }" );
    PdiPluginsRunner sleeper = ( args, timeout, cancel ) -> new PdiPluginsRunner.Local( java, dir, dir ) {
      @Override
      List<String> command( List<String> a ) {
        return List.of( java.toString(), src.toString() );
      }
    }.run( args, timeout, cancel );
    long t0 = System.nanoTime();
    PdiPluginsRunner.Result r = sleeper.run( List.of(), Duration.ofSeconds( 3 ), null );
    assertTrue( r.timedOut() );
    assertTrue( "stopped near the limit", System.nanoTime() - t0 < Duration.ofSeconds( 20 ).toNanos() );
    PdiPluginsRunner.Cancel c = new PdiPluginsRunner.Cancel();
    new Thread( () -> {
      try {
        Thread.sleep( 1500 );
      } catch ( InterruptedException ignored ) {
        // done
      }
      c.cancel();
    } ).start();
    r = sleeper.run( List.of(), Duration.ofMinutes( 1 ), c );
    assertTrue( r.cancelled() );
    Files.deleteIfExists( src );
    Files.deleteIfExists( dir );
  }
}
