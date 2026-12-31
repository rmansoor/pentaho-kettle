/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.util.Utils;

/**
 * The {@code pdi-plugins} command line this worker's PDI ships in {@code lib/} (CWDI-360), run for keeping its plugins
 * in step (CWDI-366), so a package gets exactly the checks of any install: its signature against
 * {@code plugins/.plugin-manager/trusted-keys.json}, checksums and requirements. Every change is staged; Kettle
 * applies it at the next start (CWDI-361). Runs this JVM's Java with {@code lib/*}, without a shell, with a time limit.
 */
class PdiPluginsCli {

  static final String MAIN = "org.pentaho.helix.plugins.cli.Main";
  /**
   * CWDI-636: where the command line's jars are, when the worker isn't a PDI with {@code lib/}: the worker bundled with
   * the server runs from the server's libraries. Entries as on a class path ({@code dir/*} or jar files), separated by
   * the path separator.
   */
  static final String CLASSPATH_ENV = "TRAY_PLUGIN_SYNC_CLASSPATH";
  /**
   * CWDI-636: the plugin folder this worker keeps in step, instead of {@code plugins/}. It must be one of Kettle's
   * plugin base folders ({@code KETTLE_PLUGIN_BASE_FOLDERS}), or the staged changes would never be applied.
   */
  static final String FOLDER_ENV = "TRAY_PLUGIN_SYNC_FOLDER";
  static final long TIMEOUT_MS = TimeUnit.MINUTES.toMillis( 10 );
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The command's exit code and its {@code --json} answer (an empty object when there was none). */
  static final class Result {
    final int exitCode;
    final JsonNode json;
    final String stderr;

    Result( int exitCode, JsonNode json, String stderr ) {
      this.exitCode = exitCode;
      this.json = json;
      this.stderr = stderr;
    }

    /** What went wrong, for Tray and the log: the command line's own message. */
    String message() {
      StringBuilder m = new StringBuilder();
      if ( json.hasNonNull( "error" ) ) {
        m.append( json.get( "error" ).asText() );
      }
      for ( JsonNode r : json.path( "refusals" ) ) {
        m.append( m.length() == 0 ? "" : "; " ).append( r.path( "message" ).asText() );
      }
      if ( m.length() == 0 && stderr != null && !stderr.isBlank() ) {
        String[] lines = stderr.strip().split( "\\R" );
        m.append( lines[ lines.length - 1 ] );
      }
      return m.length() == 0 ? "pdi-plugins ended with exit code " + exitCode : m.toString();
    }
  }

  private final Path java;
  /** Class path entries: {@code dir/*} or jar files. */
  private final List<String> classpath;
  private final Path plugins;
  /** Why plugin-sync is off although the command line is there; null when nothing is wrong. */
  private final String problem;
  /**
   * CWDI-636: the Kettle line given to the command line ({@code --kettle-line}), for a plugin folder with no PDI
   * {@code lib/} beside it; null lets the command line read {@code lib/kettle-core-*.jar} itself.
   */
  private final String kettleLine;

  /** As the command line reads it (helix-plugin-core PluginSettings.kettleLine): 9.4 from kettle-core-9.4.0.0-343.jar. */
  private static final Pattern KETTLE_JAR = Pattern.compile( "^kettle-core-(\\d+)\\.(\\d+)[.\\-].*\\.jar$" );

  PdiPluginsCli( Path java, Path lib, Path plugins ) {
    this( java, List.of( lib + File.separator + "*" ), plugins, null, null );
  }

  PdiPluginsCli( Path java, List<String> classpath, Path plugins, String problem, String kettleLine ) {
    this.java = java;
    this.classpath = List.copyOf( classpath );
    this.plugins = plugins;
    this.problem = problem;
    this.kettleLine = kettleLine;
  }

  /** The command line of the PDI this Carte runs from: DI_HOME, else the folder it was started in. */
  static PdiPluginsCli ofThisPdi() {
    return of( System.getenv(), baseFolders() );
  }

  /**
   * Kettle's plugin base folders, read as StagedPluginChanges reads them. Not called from there: the worker bundled with
   * the server runs the server's kettle-core, which may be older than this plugin.
   */
  static List<String> baseFolders() {
    String paths = org.pentaho.di.core.util.EnvUtil.getSystemProperty( Const.PLUGIN_BASE_FOLDERS_PROP );
    List<String> out = new ArrayList<>();
    for ( String folder : ( paths == null ? Const.DEFAULT_PLUGIN_BASE_FOLDERS : paths ).split( "," ) ) {
      if ( !folder.isBlank() ) {
        out.add( folder.trim() );
      }
    }
    return out;
  }

  /**
   * As {@link #ofThisPdi()}, with {@link #CLASSPATH_ENV} and {@link #FOLDER_ENV} from {@code env} where set (CWDI-636);
   * {@code baseFolders} are Kettle's plugin base folders.
   */
  static PdiPluginsCli of( Map<String, String> env, List<String> baseFolders ) {
    return of( env, baseFolders, runningKettleCore() );
  }

  /** As {@link #of(Map, List)}, with the kettle-core jar this worker runs ({@code null} when not from a jar). */
  static PdiPluginsCli of( Map<String, String> env, List<String> baseFolders, Path kettleCore ) {
    String home = Const.getDIHomeDirectory();
    Path di = Paths.get( Utils.isEmpty( home ) ? System.getProperty( "user.dir" ) : home ).toAbsolutePath().normalize();
    String exe = System.getProperty( "os.name", "" ).toLowerCase( Locale.ROOT ).startsWith( "windows" ) ? "java.exe" : "java";
    Path java = Paths.get( System.getProperty( "java.home" ), "bin", exe );
    String cp = env.get( CLASSPATH_ENV );
    List<String> classpath = new ArrayList<>();
    if ( Utils.isEmpty( cp ) ) {
      classpath.add( di.resolve( "lib" ) + File.separator + "*" );
    } else {
      for ( String entry : cp.split( File.pathSeparator ) ) {
        if ( !entry.isBlank() ) {
          classpath.add( entry.trim() );
        }
      }
    }
    String folder = env.get( FOLDER_ENV );
    Path plugins = Utils.isEmpty( folder ) ? di.resolve( "plugins" ) : Paths.get( folder.trim() );
    String problem = null;
    String line = null;
    if ( !Utils.isEmpty( folder ) ) {
      // no PDI lib/ beside this folder: the command line can't read the Kettle line, and would refuse every PDI plugin
      line = kettleCore == null ? null : kettleLine( kettleCore );
      if ( line == null ) {
        problem = "the Kettle line of this worker's kettle-core (" + kettleCore + ") can't be worked out, so plugins"
          + " can't be checked against it";
      }
      if ( !plugins.isAbsolute() ) {
        problem = FOLDER_ENV + " must be an absolute path: " + folder;
      } else if ( !isBaseFolder( plugins, baseFolders ) ) {
        problem = FOLDER_ENV + " (" + plugins + ") isn't one of Kettle's plugin base folders (KETTLE_PLUGIN_BASE_FOLDERS), so"
          + " staged plugin changes would never be applied";
      }
    }
    return new PdiPluginsCli( java, classpath, plugins.toAbsolutePath().normalize(), problem, line );
  }

  private static boolean isBaseFolder( Path folder, List<String> baseFolders ) {
    Path f = folder.toAbsolutePath().normalize();
    for ( String b : baseFolders ) {
      try {
        if ( Paths.get( b ).toAbsolutePath().normalize().equals( f ) ) {
          return true;
        }
      } catch ( RuntimeException notAPath ) {
        // a VFS URL or the like: not this folder
      }
    }
    return false;
  }

  /** Why plugin-sync is off although asked for (a folder that isn't a plugin base folder); null when nothing is wrong. */
  String problem() {
    return problem;
  }

  /**
   * Whether this worker has the command line ({@code helix-plugins-cli-*.jar} on its class path: by default PDI's
   * {@code lib/}) and a plugin folder it can keep in step.
   */
  boolean available() {
    if ( problem != null ) {
      return false;
    }
    for ( String entry : classpath ) {
      if ( entry.endsWith( "*" ) ) {
        Path dir = Paths.get( entry.substring( 0, entry.length() - 1 ) );
        if ( Files.isDirectory( dir ) ) {
          try ( Stream<Path> s = Files.list( dir ) ) {
            if ( s.anyMatch( p -> isCli( p.getFileName().toString() ) ) ) {
              return true;
            }
          } catch ( IOException e ) {
            // not readable: look further
          }
        }
      } else {
        Path jar = Paths.get( entry );
        if ( Files.isRegularFile( jar ) && ( isCli( jar.getFileName().toString() ) || holdsCli( jar ) ) ) {
          return true;
        }
      }
    }
    return false;
  }

  /** The jar Kettle's own classes come from, or null (classes from a folder, as in a build). */
  static Path runningKettleCore() {
    try {
      java.security.CodeSource source = Const.class.getProtectionDomain().getCodeSource();
      if ( source == null || source.getLocation() == null ) {
        return null;
      }
      Path p = Paths.get( source.getLocation().toURI() );
      return Files.isRegularFile( p ) ? p : null;
    } catch ( RuntimeException | java.net.URISyntaxException e ) {
      return null;
    }
  }

  /**
   * The Kettle line of a kettle-core jar, by the command line's own rule: the manifest's {@code Implementation-Upstream}
   * (crosswalk builds: kettle-core-2.1.0.jar is 10.1), else the jar's name; null when neither says.
   */
  static String kettleLine( Path jar ) {
    try ( JarFile j = new JarFile( jar.toFile() ) ) {
      String upstream = j.getManifest() == null ? null
        : j.getManifest().getMainAttributes().getValue( "Implementation-Upstream" );
      if ( upstream != null && upstream.matches( "\\d+\\.\\d+" ) ) {
        return upstream;
      }
    } catch ( IOException ignored ) {
      // fall back to the name
    }
    Matcher m = KETTLE_JAR.matcher( jar.getFileName().toString() );
    return m.matches() && Integer.parseInt( m.group( 1 ) ) >= 9 ? m.group( 1 ) + "." + m.group( 2 ) : null;
  }

  /** A jar named on the class path is the command line when it holds its main class, whatever its name. */
  private static boolean holdsCli( Path jar ) {
    try ( JarFile j = new JarFile( jar.toFile() ) ) {
      return j.getEntry( MAIN.replace( '.', '/' ) + ".class" ) != null;
    } catch ( IOException e ) {
      return false;
    }
  }

  private static boolean isCli( String fileName ) {
    return fileName.startsWith( "helix-plugins-cli" ) && fileName.endsWith( ".jar" );
  }

  Path plugins() {
    return plugins;
  }

  List<String> command( List<String> args ) {
    List<String> cmd = new ArrayList<>();
    cmd.add( java.toString() );
    cmd.add( "-cp" );
    cmd.add( String.join( File.pathSeparator, classpath ) );
    cmd.add( MAIN );
    cmd.add( "--pdi" );
    cmd.add( plugins.toString() );
    if ( kettleLine != null ) {
      cmd.add( "--kettle-line" );
      cmd.add( kettleLine );
    }
    cmd.addAll( args );
    cmd.add( "--json" );
    return cmd;
  }

  /** Runs {@code pdi-plugins} with {@code args}; a command that runs too long is stopped. */
  Result run( List<String> args ) throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder( command( args ) );
    pb.redirectInput( ProcessBuilder.Redirect.from( new File( System.getProperty( "os.name", "" ).toLowerCase()
      .startsWith( "windows" ) ? "NUL" : "/dev/null" ) ) );
    Process p = pb.start();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    Thread o = drain( p.getInputStream(), out );
    Thread e = drain( p.getErrorStream(), err );
    if ( !p.waitFor( TIMEOUT_MS, TimeUnit.MILLISECONDS ) ) {
      p.destroyForcibly();
      o.join( 5000 );
      e.join( 5000 );
      return new Result( -1, JSON.createObjectNode().put( "error", "pdi-plugins didn't finish within "
        + TIMEOUT_MS / 60000 + " minutes" ), err.toString( StandardCharsets.UTF_8 ) );
    }
    o.join( 5000 );
    e.join( 5000 );
    JsonNode json;
    try {
      json = JSON.readTree( out.toString( StandardCharsets.UTF_8 ) );
    } catch ( IOException notJson ) {
      json = null;
    }
    return new Result( p.exitValue(), json == null || !json.isObject() ? JSON.createObjectNode() : json,
      err.toString( StandardCharsets.UTF_8 ) );
  }

  private static Thread drain( InputStream in, ByteArrayOutputStream to ) {
    Thread t = new Thread( () -> {
      try ( InputStream i = in ) {
        i.transferTo( to );
      } catch ( IOException ignored ) {
        // the process ended
      }
    }, "pdi-plugins-output" );
    t.setDaemon( true );
    t.start();
    return t;
  }
}
