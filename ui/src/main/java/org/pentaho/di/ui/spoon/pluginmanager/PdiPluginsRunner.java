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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Runs the {@code pdi-plugins} command line that ships with PDI (CWDI-360) for the Plugin Manager window (CWDI-363), so
 * the window has the same checks, messages and exit codes as the command line, and Kettle no build dependency on
 * helix-plugin-core. It runs Spoon's own Java with {@code lib/*} on the class path, without a shell, with
 * {@code --pdi <plugins folder> ... --json}, a time limit and a way to cancel.
 */
public interface PdiPluginsRunner {

  /** The main class of helix-plugin-core's command line, in {@code lib/helix-plugins-cli-*.jar}. */
  String MAIN = "org.pentaho.helix.plugins.cli.Main";

  /**
   * One run's outcome.
   *
   * @param exitCode the command line's exit code; -1 when it timed out or was cancelled
   */
  record Result( int exitCode, String stdout, String stderr, boolean timedOut, boolean cancelled ) { }

  /** Asks a running command to stop. */
  final class Cancel {
    private final AtomicBoolean asked = new AtomicBoolean();

    public void cancel() {
      asked.set( true );
    }

    public boolean asked() {
      return asked.get();
    }
  }

  /**
   * Runs {@code pdi-plugins} with {@code args} (without {@code --pdi} and {@code --json}, which are added).
   *
   * @throws IOException when the command line can't be started
   */
  Result run( List<String> args, Duration timeout, Cancel cancel ) throws IOException;

  /** The command line of this PDI: {@code <home>/lib} and {@code <home>/plugins}, with the Java Spoon runs on. */
  class Local implements PdiPluginsRunner {
    private final Path javaExe;
    private final Path lib;
    private final Path plugins;

    public Local( Path javaExe, Path lib, Path plugins ) {
      this.javaExe = javaExe;
      this.lib = lib;
      this.plugins = plugins;
    }

    /** For the PDI in {@code diHome}, with {@code java.home}'s Java. */
    public static Local of( Path diHome ) {
      Path home = Path.of( System.getProperty( "java.home" ) );
      Path java = home.resolve( "bin" ).resolve( isWindows() ? "java.exe" : "java" );
      return new Local( java, diHome.resolve( "lib" ), diHome.resolve( "plugins" ) );
    }

    public Path plugins() {
      return plugins;
    }

    /** Whether this PDI ships the command line: a {@code helix-plugins-cli} jar in {@code lib}. */
    public boolean available() {
      if ( !Files.isDirectory( lib ) ) {
        return false;
      }
      try ( Stream<Path> s = Files.list( lib ) ) {
        return s.anyMatch( p -> p.getFileName().toString().startsWith( "helix-plugins-cli" ) );
      } catch ( IOException e ) {
        return false;
      }
    }

    /** The full command: no shell, so nothing in {@code args} is interpreted. */
    List<String> command( List<String> args ) {
      List<String> cmd = new ArrayList<>();
      cmd.add( javaExe.toString() );
      cmd.add( "-cp" );
      cmd.add( lib + File.separator + "*" );
      cmd.add( MAIN );
      cmd.add( "--pdi" );
      cmd.add( plugins.toString() );
      cmd.addAll( args );
      cmd.add( "--json" );
      return cmd;
    }

    @Override
    public Result run( List<String> args, Duration timeout, Cancel cancel ) throws IOException {
      ProcessBuilder pb = new ProcessBuilder( command( args ) );
      pb.redirectInput( ProcessBuilder.Redirect.from( new File( isWindows() ? "NUL" : "/dev/null" ) ) );
      java.lang.Process p = pb.start();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ByteArrayOutputStream err = new ByteArrayOutputStream();
      Thread o = drain( p.getInputStream(), out );
      Thread e = drain( p.getErrorStream(), err );
      long end = System.nanoTime() + timeout.toNanos();
      boolean timedOut = false;
      boolean cancelled = false;
      try {
        while ( !p.waitFor( 200, TimeUnit.MILLISECONDS ) ) {
          if ( cancel != null && cancel.asked() ) {
            cancelled = true;
            break;
          }
          if ( System.nanoTime() > end ) {
            timedOut = true;
            break;
          }
        }
      } catch ( InterruptedException x ) {
        Thread.currentThread().interrupt();
        cancelled = true;
      }
      if ( timedOut || cancelled ) {
        p.destroyForcibly();
      }
      join( o );
      join( e );
      return new Result( timedOut || cancelled ? -1 : p.exitValue(), out.toString( StandardCharsets.UTF_8 ),
        err.toString( StandardCharsets.UTF_8 ), timedOut, cancelled );
    }

    private static Thread drain( InputStream in, ByteArrayOutputStream to ) {
      Thread t = new Thread( () -> {
        try ( in ) {
          in.transferTo( to );
        } catch ( IOException ignored ) {
          // the process ended
        }
      }, "pdi-plugins-output" );
      t.setDaemon( true );
      t.start();
      return t;
    }

    private static void join( Thread t ) {
      try {
        t.join( 5000 );
      } catch ( InterruptedException x ) {
        Thread.currentThread().interrupt();
      }
    }

    private static boolean isWindows() {
      return System.getProperty( "os.name", "" ).toLowerCase().startsWith( "windows" );
    }
  }
}
