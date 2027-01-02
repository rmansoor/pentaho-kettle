/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import org.junit.After;
import org.junit.Test;

import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** SMB is offered in PDI only with PDI's Bouncy Castle 1.79 or later (CWBA-1046). */
public class StorageTypesTest {

  @After
  public void reset() {
    StorageTypes.use();
  }

  @Test
  public void smbIsOfferedWithBouncyCastle() {
    ClassLoader here = getClass().getClassLoader();
    // the tests run with PDI's own bcprov-jdk15to18, from the engine
    assertNull( BouncyCastle.problem( here ) );
    StorageTypes.load( here );
    assertTrue( StorageTypes.of( "smb" ).isPresent() );
    assertTrue( StorageTypes.of( "s3" ).isPresent() );
    assertFalse( "the machine's disk is never offered", StorageTypes.of( "local" ).isPresent() );
  }

  @Test
  public void withoutAGoodBouncyCastleSmbIsLeftOut() throws Exception {
    StorageTypes.use();
    StorageTypes.load( getClass().getClassLoader(), "PDI's Bouncy Castle is 1.78; SMB needs 1.79 or later" );
    assertFalse( StorageTypes.of( "smb" ).isPresent() );
    assertTrue( StorageTypes.of( "s3" ).isPresent() );
    try ( URLClassLoader none = new URLClassLoader( new URL[ 0 ], null ) ) {
      assertTrue( BouncyCastle.problem( none ).contains( "1.79 or later" ) );
    }
    assertNull( BouncyCastle.problemOf( "1.85.2" ) );
    assertTrue( BouncyCastle.problemOf( "1.78.1" ).contains( "1.78.1" ) );
  }
}
