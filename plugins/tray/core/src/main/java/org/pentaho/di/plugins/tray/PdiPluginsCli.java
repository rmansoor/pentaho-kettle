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
import java.util.concurrent.TimeUnit;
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
  private final Path lib;
  private final Path plugins;

  PdiPluginsCli( Path java, Path lib, Path plugins ) {
    this.java = java;
    this.lib = lib;
    this.plugins = plugins;
  }

  /** The command line of the PDI this Carte runs from: DI_HOME, else the folder it was started in. */
  static PdiPluginsCli ofThisPdi() {
    String home = Const.getDIHomeDirectory();
    Path di = Paths.get( Utils.isEmpty( home ) ? System.getProperty( "user.dir" ) : home ).toAbsolutePath().normalize();
    String exe = System.getProperty( "os.name", "" ).toLowerCase().startsWith( "windows" ) ? "java.exe" : "java";
    return new PdiPluginsCli( Paths.get( System.getProperty( "java.home" ), "bin", exe ), di.resolve( "lib" ),
      di.resolve( "plugins" ) );
  }

  /** Whether this PDI ships the command line ({@code lib/helix-plugins-cli-*.jar}). */
  boolean available() {
    if ( !Files.isDirectory( lib ) ) {
      return false;
    }
    try ( Stream<Path> s = Files.list( lib ) ) {
      return s.anyMatch( p -> p.getFileName().toString().startsWith( "helix-plugins-cli" ) );
    } catch ( IOException e ) {
      return false;
    }
  }

  Path plugins() {
    return plugins;
  }

  List<String> command( List<String> args ) {
    List<String> cmd = new ArrayList<>();
    cmd.add( java.toString() );
    cmd.add( "-cp" );
    cmd.add( lib + File.separator + "*" );
    cmd.add( MAIN );
    cmd.add( "--pdi" );
    cmd.add( plugins.toString() );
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
