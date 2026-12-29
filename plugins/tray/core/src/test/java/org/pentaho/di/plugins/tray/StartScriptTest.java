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
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * CWDI-451: carte.sh adds the out-of-memory marker flag, and leaves it out, with a warning, for a path that would
 * break spoon.sh's eval or run part of it.
 */
public class StartScriptTest {

  private static final Path CARTE_SH = Path.of( "../../../assemblies/static/src/main/resources-filtered/carte.sh" );

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path bin;

  @Before
  public void setUp() throws Exception {
    assumeFalse( System.getProperty( "os.name" ).toLowerCase().contains( "win" ) );
    assumeTrue( Files.isRegularFile( CARTE_SH ) && new File( "/bin/sh" ).canExecute() );
    bin = tmp.newFolder( "bin" ).toPath();
    Files.copy( CARTE_SH, bin.resolve( "carte.sh" ) );
    // Stands in for spoon.sh: the same eval of OPT, printing each argument the JVM would get on its own line.
    Files.writeString( bin.resolve( "spoon.sh" ), "#!/bin/sh\neval \"printf '%s\\n'\" \"$OPT\"\n" );
    assertTrue( bin.resolve( "spoon.sh" ).toFile().setExecutable( true ) );
  }

  /** What the JVM would get, and what the script said on stderr. */
  private String[] run( Map<String, String> env ) throws Exception {
    ProcessBuilder pb = new ProcessBuilder( "/bin/sh", bin.resolve( "carte.sh" ).toString() );
    pb.environment().clear();
    pb.environment().put( "PATH", "/usr/bin:/bin" );
    pb.environment().put( "HOME", tmp.getRoot().toString() );
    pb.environment().putAll( env );
    Path err = tmp.newFile().toPath();
    pb.redirectError( err.toFile() );
    Process p = pb.start();
    String out = new String( p.getInputStream().readAllBytes(), StandardCharsets.UTF_8 );
    assertTrue( p.waitFor( 30, TimeUnit.SECONDS ) );
    return new String[] { out, Files.readString( err ) };
  }

  @Test
  public void theMarkerGoesUnderKettleHomeEvenWithASpace() throws Exception {
    String home = tmp.getRoot() + "/kettle home";
    String[] r = run( Map.of( "KETTLE_HOME", home ) );
    assertTrue( r[ 0 ], r[ 0 ].contains( "-XX:OnOutOfMemoryError=touch '" + home + "/.kettle/tray-worker.oom'\n" ) );
    assertTrue( r[ 0 ], r[ 0 ].contains( "-Dtray.oom.marker=" + home + "/.kettle/tray-worker.oom\n" ) );
    assertEquals( "", r[ 1 ] );
  }

  @Test
  public void aPathThatWouldBreakTheCommandIsLeftOutWithAWarning() throws Exception {
    Path ran = tmp.getRoot().toPath().resolve( "ran" );
    for ( String bad : new String[] { "/a'b", "/a\"b", "/a$(touch " + ran + ")b", "/a`touch " + ran + "`b", "/a\\b" } ) {
      String[] r = run( Map.of( "TRAY_OOM_MARKER", bad ) );
      assertFalse( bad + ": " + r[ 0 ], r[ 0 ].contains( "OnOutOfMemoryError" ) );
      assertFalse( bad + ": " + r[ 0 ], r[ 0 ].contains( "tray.oom.marker" ) );
      assertTrue( bad + ": " + r[ 1 ], r[ 1 ].contains( "no out-of-memory marker" ) );
      assertFalse( bad, Files.exists( ran ) );
    }
    String[] r = run( Map.of( "KETTLE_HOME", "/opt/it's" ) );
    assertFalse( r[ 0 ], r[ 0 ].contains( "OnOutOfMemoryError" ) );
    assertTrue( r[ 1 ], r[ 1 ].contains( "no out-of-memory marker" ) );
  }

  @Test
  public void aFlagTheAdminSetIsLeftAlone() throws Exception {
    String[] r = run( Map.of( "PENTAHO_DI_JAVA_OPTIONS", "-XX:OnOutOfMemoryError=true" ) );
    assertFalse( r[ 0 ], r[ 0 ].contains( "tray.oom.marker" ) );
  }
}
