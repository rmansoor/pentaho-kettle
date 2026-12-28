/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The temporary folders of server runs: one per run, random, for the worker's user only. */
public class ServerRunFilesTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Before
  public void posix() {
    assumeTrue( FileSystems.getDefault().supportedFileAttributeViews().contains( "posix" ) );
  }

  private static String rights( Path p ) throws Exception {
    return PosixFilePermissions.toString( Files.getPosixFilePermissions( p ) );
  }

  @Test
  public void newFoldersAreForTheOwnerOnly() throws Exception {
    Path worker = tmp.getRoot().toPath().resolve( ServerRunFiles.FOLDER ).resolve( ServerRunFiles.fileName( "w1" ) );
    Path run = ServerRunFiles.create( worker, "run-1", 1 );
    assertEquals( "rwx------", rights( run ) );
    assertEquals( "rwx------", rights( worker ) );
    assertEquals( "rwx------", rights( worker.getParent() ) );
  }

  @Test
  public void foldersMadeBeforeWithWiderRightsAreClosed() throws Exception {
    Path runs = tmp.getRoot().toPath().resolve( ServerRunFiles.FOLDER );
    Path worker = runs.resolve( ServerRunFiles.fileName( "w1" ) );
    Files.createDirectories( worker );
    Files.setPosixFilePermissions( runs, PosixFilePermissions.fromString( "rwxr-xr-x" ) );
    Files.setPosixFilePermissions( worker, PosixFilePermissions.fromString( "rwxrwxrwx" ) );
    ServerRunFiles.create( worker, "run-1", 1 );
    assertEquals( "rwx------", rights( worker ) );
    assertEquals( "rwx------", rights( runs ) );
  }

  @Test
  public void onlyTheTrayRunsFolderAboveIsChanged() throws Exception {
    Path elsewhere = tmp.newFolder( "elsewhere" ).toPath();
    Files.setPosixFilePermissions( elsewhere, PosixFilePermissions.fromString( "rwxr-xr-x" ) );
    ServerRunFiles.create( elsewhere.resolve( "w" ), "run-1", 1 );
    assertEquals( "rwxr-xr-x", rights( elsewhere ) );
  }

  @Test
  public void eachRunGetsANewFolderWithARandomName() throws Exception {
    Path worker = tmp.getRoot().toPath().resolve( "w" );
    Path a = ServerRunFiles.create( worker, "run-1", 1 );
    Path b = ServerRunFiles.create( worker, "run-1", 1 );
    assertNotEquals( a, b );
    String random = a.getFileName().toString().substring( "run-1-1-".length() );
    assertTrue( a.toString(), random.length() >= 10 );
  }

  @Test
  public void deleteRemovesTheFolderAndAllInIt() throws Exception {
    Path run = ServerRunFiles.create( tmp.getRoot().toPath().resolve( "w" ), "run-1", 1 );
    Files.createDirectories( run.resolve( "a/b" ) );
    Files.writeString( run.resolve( "a/b/c.txt" ), "x" );
    ServerRunFiles.delete( run );
    assertFalse( Files.exists( run ) );
  }
}
