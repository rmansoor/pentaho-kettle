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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * CWDI-461: worker.sh of the Linux worker package turns worker.properties into the Tray plugin's settings and starts
 * Carte with the out-of-memory exit. Run against a stand-in carte.sh that prints what it was given.
 */
public class WorkerPackageScriptTest {

  private static final Path SRC = Path.of( "../../../assemblies/worker/src/main/worker/linux" );

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private Path pkg;

  @Before
  public void setUp() throws Exception {
    assumeFalse( System.getProperty( "os.name" ).toLowerCase().contains( "win" ) );
    assumeTrue( Files.isRegularFile( SRC.resolve( "worker.sh" ) ) && new File( "/bin/sh" ).canExecute() );
    pkg = tmp.newFolder( "helix worker" ).toPath();
    Files.copy( SRC.resolve( "worker.sh" ), pkg.resolve( "worker.sh" ) );
    Files.copy( SRC.resolve( "worker.properties" ), pkg.resolve( "worker.properties" ) );
    Path di = Files.createDirectories( pkg.resolve( "data-integration" ) );
    Files.writeString( di.resolve( "carte.sh" ), "#!/bin/sh\n"
      + "echo \"args=$*\"\n"
      + "for v in TRAY_ENABLED TRAY_URL TRAY_TOKEN TRAY_WORKER_ID TRAY_ADVERTISED_URL TRAY_SLOTS TRAY_LABELS KETTLE_HOME "
      + "PENTAHO_DI_JAVA_OPTIONS; do eval \"echo $v=\\${$v-UNSET}\"; done\n" );
    assertTrue( di.resolve( "carte.sh" ).toFile().setExecutable( true ) );
    Files.setPosixFilePermissions( pkg.resolve( "worker.properties" ), PosixFilePermissions.fromString( "rw-------" ) );
  }

  private void props( String text ) throws Exception {
    Files.writeString( pkg.resolve( "worker.properties" ), text );
  }

  /** {stdout, stderr, exit code}. */
  private String[] run( Map<String, String> env ) throws Exception {
    ProcessBuilder pb = new ProcessBuilder( "/bin/sh", pkg.resolve( "worker.sh" ).toString() );
    pb.environment().clear();
    pb.environment().put( "PATH", "/usr/bin:/bin" );
    pb.environment().put( "HOME", tmp.getRoot().toString() );
    pb.environment().putAll( env );
    Path err = tmp.newFile().toPath();
    pb.redirectError( err.toFile() );
    Process p = pb.start();
    String out = new String( p.getInputStream().readAllBytes(), StandardCharsets.UTF_8 );
    assertTrue( p.waitFor( 30, TimeUnit.SECONDS ) );
    return new String[] { out, Files.readString( err ), Integer.toString( p.exitValue() ) };
  }

  @Test
  public void theShippedFileNeedsTheTwoValues() throws Exception {
    String[] r = run( Map.of() );
    assertNotEquals( r[ 0 ], "0", r[ 2 ] );
    assertTrue( r[ 1 ], r[ 1 ].contains( "tray.url" ) );
    assertFalse( r[ 0 ].contains( "args=" ) );
  }

  @Test
  public void theTwoValuesAreEnoughAndTheRestHasDefaults() throws Exception {
    Files.writeString( pkg.resolve( "token" ), "s3cret-token\n" );
    Files.writeString( pkg.resolve( "worker.properties" ),
      "tray.url = https://tray.example:8070\ntray.token.file=" + pkg.resolve( "token" ) + "\n" );
    String[] r = run( Map.of() );
    assertEquals( r[ 1 ], "0", r[ 2 ] );
    String out = r[ 0 ];
    assertTrue( out, out.contains( "args=0.0.0.0 8081\n" ) );
    assertTrue( out, out.contains( "TRAY_ENABLED=true\n" ) );
    assertTrue( out, out.contains( "TRAY_URL=https://tray.example:8070\n" ) );
    assertTrue( out, out.contains( "TRAY_TOKEN=s3cret-token\n" ) );
    assertTrue( out, out.contains( "TRAY_ADVERTISED_URL=http://" ) && out.contains( ":8081\n" ) );
    assertTrue( out, out.contains( "TRAY_SLOTS=UNSET\n" ) );
    assertTrue( out, out.contains( "KETTLE_HOME=" + pkg.resolve( "work" ) + "\n" ) );
    assertTrue( out, out.contains( "-XX:MaxRAMPercentage=70" ) );
    assertTrue( out, out.contains( "-XX:+ExitOnOutOfMemoryError" ) );
    assertFalse( "the token stays out of the command line", out.contains( "args=" ) && out.split( "args=" )[ 1 ]
      .split( "\n" )[ 0 ].contains( "s3cret" ) );
    // Carte gets its own random login, not the stock one
    Path pwd = pkg.resolve( "work/.kettle/kettle.pwd" );
    assertTrue( Files.isRegularFile( pwd ) );
    assertEquals( "rw-------", PosixFilePermissions.toString( Files.getPosixFilePermissions( pwd ) ) );
    String login = Files.readString( pwd );
    assertTrue( login, login.matches( "worker: [A-Za-z0-9]{32}\n" ) );
    run( Map.of() );
    assertEquals( "kept on the next start", login, Files.readString( pwd ) );
    assertFalse( r[ 1 ], r[ 1 ].contains( "s3cret" ) );
  }

  @Test
  public void everySettingIsPassedOn() throws Exception {
    props( "tray.url=https://tray:8070\nworker.id=etl-7\nport=9081\nbind=10.0.0.7\nadvertised.url=https://etl-7:9081\n"
      + "slots=6\nlabels=big-memory=true,region=eu\nheap=12g\n" );
    String[] r = run( Map.of( "TRAY_TOKEN", "from-env" ) );
    assertEquals( r[ 1 ], "0", r[ 2 ] );
    String out = r[ 0 ];
    assertTrue( out, out.contains( "args=10.0.0.7 9081\n" ) );
    assertTrue( out, out.contains( "TRAY_TOKEN=from-env\n" ) );
    assertTrue( out, out.contains( "TRAY_WORKER_ID=etl-7\n" ) );
    assertTrue( out, out.contains( "TRAY_ADVERTISED_URL=https://etl-7:9081\n" ) );
    assertTrue( out, out.contains( "TRAY_SLOTS=6\n" ) );
    assertTrue( out, out.contains( "TRAY_LABELS=big-memory=true,region=eu\n" ) );
    assertTrue( out, out.contains( "-Xmx12g" ) && !out.contains( "MaxRAMPercentage" ) );
    props( "tray.url=https://tray:8070\nheap=55%\n" );
    assertTrue( run( Map.of( "TRAY_TOKEN", "t" ) )[ 0 ].contains( "-XX:MaxRAMPercentage=55" ) );
  }

  @Test
  public void aTokenInTheFileThatOthersCanReadIsWarnedAbout() throws Exception {
    props( "tray.url=https://tray:8070\ntray.token=in-the-file\n" );
    Files.setPosixFilePermissions( pkg.resolve( "worker.properties" ), PosixFilePermissions.fromString( "rw-r--r--" ) );
    String[] r = run( Map.of() );
    assertEquals( r[ 1 ], "0", r[ 2 ] );
    assertTrue( r[ 0 ], r[ 0 ].contains( "TRAY_TOKEN=in-the-file\n" ) );
    assertTrue( r[ 1 ], r[ 1 ].contains( "readable by others" ) );
    assertFalse( r[ 1 ], r[ 1 ].contains( "in-the-file" ) );
    Files.setPosixFilePermissions( pkg.resolve( "worker.properties" ), PosixFilePermissions.fromString( "rw-------" ) );
    assertFalse( run( Map.of() )[ 1 ].contains( "readable by others" ) );
  }

  @Test
  public void aBadValueStopsItWithAMessage() throws Exception {
    Map<String, String> token = new HashMap<>( Map.of( "TRAY_TOKEN", "t" ) );
    for ( String bad : new String[] { "port=80a", "heap=lots", "heap=120%", "worker.id=a b", "tray.url=ftp://x" } ) {
      props( "tray.url=https://tray:8070\n" + bad + "\n" );
      String[] r = run( token );
      assertNotEquals( bad, "0", r[ 2 ] );
      assertTrue( bad + ": " + r[ 1 ], r[ 1 ].contains( bad.split( "=" )[ 0 ] ) );
    }
  }
}
