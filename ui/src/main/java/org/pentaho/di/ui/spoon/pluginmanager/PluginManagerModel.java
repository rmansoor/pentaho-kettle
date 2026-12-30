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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;

/**
 * What the Plugin Manager window (CWDI-363) shows and does, without SWT. Every action is a {@code pdi-plugins} command
 * ({@link PdiPluginsRunner}) and every change is staged: it applies at the next start of the designer (CWDI-361).
 * Install from a file, install or update from the catalog, and cancel a waiting change; remove and roll back stay in
 * {@code pdi-plugins}.
 */
public final class PluginManagerModel {

  /** Reading and listing. */
  static final Duration READ = Duration.ofMinutes( 2 );
  /** A download from the catalog may take a while. */
  static final Duration CHANGE = Duration.ofMinutes( 10 );

  /** A plugin id as the package format has it, and an optional version after {@code @}. */
  private static final Pattern ID = Pattern.compile( "[a-z][a-z0-9-]{1,63}" );
  private static final Pattern VERSION = Pattern.compile( "\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.-]+)?" );

  /** One plugin folder; {@code managed}: installed by the Plugin Manager, with an id and version. */
  public record Installed( String folder, String id, String name, String version, boolean managed,
                           String license, PluginLicenseStates.State licenseState ) { }

  /** A change waiting for the next start. */
  public record Pending( String id, String action, String version ) { }

  /** A version the catalog offers: to install ({@code installed} null) or as an update. */
  public record Offer( String id, String name, String installed, String version, String channel,
                       String newerVersion, String newerNotHere ) {
    public boolean beta() {
      return "beta".equals( channel );
    }
  }

  /** The plugin folder's state. */
  public record Listing( List<Installed> plugins, List<Pending> pending ) { }

  /**
   * What the catalog offers this PDI.
   *
   * @param source  {@code portal} or {@code mirror}
   * @param linked  false when this PDI isn't linked to the portal and has no catalog mirror
   * @param problem why the catalog can't be read, or null
   */
  public record Catalog( boolean linked, String source, String address, Long ageDays, List<Offer> available,
                         List<Offer> updates, List<String> warnings, String problem ) { }

  /** How an action went: {@code ok}, and the command line's own message. */
  public record Outcome( boolean ok, String message ) { }

  private final PdiPluginsRunner runner;
  private final PluginLicenseStates licenses;

  public PluginManagerModel( PdiPluginsRunner runner, PluginLicenseStates licenses ) {
    this.runner = runner;
    this.licenses = licenses;
  }

  /** The plugin folders, and the changes waiting for the next start. */
  public Listing list( PdiPluginsRunner.Cancel cancel ) throws IOException {
    Answer a = run( List.of( "list" ), READ, cancel );
    if ( a.code != 0 ) {
      throw new IOException( a.message() );
    }
    List<Installed> plugins = new ArrayList<>();
    for ( Object o : array( a.json, "plugins" ) ) {
      JSONObject p = (JSONObject) o;
      boolean managed = Boolean.TRUE.equals( p.get( "managed" ) );
      String license = text( p, "license" );
      plugins.add( new Installed( text( p, "folder" ), text( p, "id" ), text( p, "name" ), text( p, "version" ),
        managed, license, managed ? PluginLicenseStates.of( licenses, license ) : null ) );
    }
    List<Pending> pending = new ArrayList<>();
    for ( Object o : array( a.json, "pending" ) ) {
      JSONObject p = (JSONObject) o;
      pending.add( new Pending( text( p, "id" ), text( p, "action" ), text( p, "version" ) ) );
    }
    return new Listing( plugins, pending );
  }

  /** What the catalog (the linked portal, or the catalog mirror) offers; never throws for a catalog problem. */
  public Catalog catalog( boolean beta, PdiPluginsRunner.Cancel cancel ) throws IOException {
    List<String> args = new ArrayList<>( List.of( "available" ) );
    if ( beta ) {
      args.add( "--beta" );
    }
    Answer a = run( args, READ, cancel );
    List<String> warnings = new ArrayList<>();
    for ( Object w : array( a.json, "warnings" ) ) {
      warnings.add( String.valueOf( w ) );
    }
    String source = a.json.containsKey( "mirror" ) ? "mirror" : a.json.containsKey( "portal" ) ? "portal" : null;
    String address = source == null ? null : text( a.json, source );
    Object age = a.json.get( "catalogAgeDays" );
    Long ageDays = age instanceof Number n ? n.longValue() : null;
    if ( a.code != 0 && a.code != 2 ) {
      String error = text( a.json, "error" );
      boolean notLinked = a.code == 1 && error != null && error.contains( "isn't linked" );
      return new Catalog( !notLinked, source, address, ageDays, List.of(), List.of(), warnings,
        notLinked ? null : a.message() );
    }
    return new Catalog( true, source, address, ageDays, offers( a.json, "available" ), offers( a.json, "updates" ),
      warnings, null );
  }

  /** Stages an install, or an upgrade of an installed plugin, from a package file. */
  public Outcome installFile( Path file, boolean upgrade, PdiPluginsRunner.Cancel cancel ) throws IOException {
    return staged( run( List.of( upgrade ? "upgrade" : "install", file.toAbsolutePath().toString(), "--yes" ), CHANGE,
      cancel ) );
  }

  /** Stages an install or update of {@code offer} from the catalog. */
  public Outcome installFromCatalog( Offer offer, PdiPluginsRunner.Cancel cancel ) throws IOException {
    if ( !ID.matcher( offer.id() ).matches() || offer.version() == null || !VERSION.matcher( offer.version() ).matches() ) {
      return new Outcome( false, "Not a plugin id and version: " + offer.id() + " " + offer.version() );
    }
    List<String> args = new ArrayList<>( List.of( offer.installed() == null ? "install" : "upgrade",
      offer.id() + "@" + offer.version(), "--yes" ) );
    if ( offer.beta() ) {
      args.add( "--beta" );
    }
    return staged( run( args, CHANGE, cancel ) );
  }

  /** Drops the change waiting for {@code id}. */
  public Outcome cancel( String id, PdiPluginsRunner.Cancel cancel ) throws IOException {
    if ( !ID.matcher( id ).matches() ) {
      return new Outcome( false, "Not a plugin id: " + id );
    }
    Answer a = run( List.of( "cancel", id ), READ, cancel );
    return new Outcome( a.code == 0, a.code == 0 ? null : a.message() );
  }

  /**
   * Links this PDI to the license portal with a server link token. The token goes to the command line in a file only
   * this user can read, which is deleted afterwards, also when linking fails; it is never on a command line or in a
   * log. {@code token} is cleared.
   */
  public Outcome link( String portal, char[] token, PdiPluginsRunner.Cancel cancel ) throws IOException {
    Path dir = null;
    Path file = null;
    try {
      dir = Files.createTempDirectory( "pdi-plugins-link-" );
      file = dir.resolve( "link.token" );
      if ( FileSystems.getDefault().supportedFileAttributeViews().contains( "posix" ) ) {
        Files.setPosixFilePermissions( dir, PosixFilePermissions.fromString( "rwx------" ) );
        Files.createFile( file, PosixFilePermissions.asFileAttribute( PosixFilePermissions.fromString( "rw-------" ) ) );
      } else {
        Files.createFile( file );
        java.io.File f = file.toFile();
        f.setReadable( false, false );
        f.setWritable( false, false );
        f.setReadable( true, true );
        f.setWritable( true, true );
      }
      byte[] bytes = new String( token ).trim().getBytes( StandardCharsets.UTF_8 );
      try {
        Files.write( file, bytes );
      } finally {
        Arrays.fill( bytes, (byte) 0 );
      }
      Answer a = run( List.of( "link", "--portal", portal.trim(), "--token-file", file.toString() ), READ, cancel );
      return new Outcome( a.code == 0, a.code == 0 ? null : a.message() );
    } finally {
      Arrays.fill( token, '\0' );
      if ( file != null ) {
        Files.deleteIfExists( file );
      }
      if ( dir != null ) {
        Files.deleteIfExists( dir );
      }
    }
  }

  /** Forgets the portal link. */
  public Outcome unlink( PdiPluginsRunner.Cancel cancel ) throws IOException {
    Answer a = run( List.of( "unlink" ), READ, cancel );
    return new Outcome( a.code == 0 || a.code == 2, a.code == 0 || a.code == 2 ? null : a.message() );
  }

  /** Exit 3 (restart needed): staged for the next start. */
  private static Outcome staged( Answer a ) {
    return new Outcome( a.code == 3, a.code == 3 ? null : a.message() );
  }

  private static List<Offer> offers( JSONObject json, String key ) {
    List<Offer> out = new ArrayList<>();
    for ( Object o : array( json, key ) ) {
      JSONObject x = (JSONObject) o;
      StringBuilder why = new StringBuilder();
      for ( Object w : array( x, "newerNotHere" ) ) {
        why.append( why.length() == 0 ? "" : "; " ).append( w );
      }
      out.add( new Offer( text( x, "id" ), text( x, "name" ), text( x, "installed" ), text( x, "version" ),
        text( x, "channel" ), text( x, "newerVersion" ), why.length() == 0 ? null : why.toString() ) );
    }
    return out;
  }

  /** A command's exit code and JSON, and its message for the user when it failed. */
  private record Answer( int code, JSONObject json, String stderr, boolean timedOut, boolean cancelled ) {
    String message() {
      if ( cancelled ) {
        return "Cancelled.";
      }
      if ( timedOut ) {
        return "pdi-plugins didn't answer in time; nothing more is done.";
      }
      StringBuilder m = new StringBuilder();
      String error = text( json, "error" );
      if ( error != null ) {
        m.append( error );
      }
      for ( Object o : array( json, "refusals" ) ) {
        String r = text( (JSONObject) o, "message" );
        if ( r != null ) {
          m.append( m.length() == 0 ? "" : "\n" ).append( r );
        }
      }
      if ( m.length() == 0 && stderr != null && !stderr.isBlank() ) {
        String[] lines = stderr.strip().split( "\\R" );
        m.append( lines[ lines.length - 1 ] );
      }
      return m.length() == 0 ? "pdi-plugins ended with exit code " + code : m.toString();
    }
  }

  private Answer run( List<String> args, Duration timeout, PdiPluginsRunner.Cancel cancel ) throws IOException {
    PdiPluginsRunner.Result r = runner.run( args, timeout, cancel );
    JSONObject json = new JSONObject();
    if ( r.stdout() != null && !r.stdout().isBlank() ) {
      try {
        Object o = new JSONParser().parse( r.stdout() );
        if ( o instanceof JSONObject j ) {
          json = j;
        }
      } catch ( ParseException e ) {
        // not JSON: the message comes from stderr
      }
    }
    return new Answer( r.exitCode(), json, r.stderr(), r.timedOut(), r.cancelled() );
  }

  private static JSONArray array( JSONObject json, String key ) {
    Object o = json == null ? null : json.get( key );
    return o instanceof JSONArray a ? a : new JSONArray();
  }

  private static String text( JSONObject json, String key ) {
    Object o = json == null ? null : json.get( key );
    return o == null ? null : String.valueOf( o );
  }
}
