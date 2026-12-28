/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class PdiVersionTest {

  @Test
  public void kettlesOwnVersionWins() {
    assertEquals( "11.1.0.0-7", PdiVersion.pick( () -> "11.1.0.0-7", () -> "11.1.0.0-SNAPSHOT" ) );
  }

  @Test
  public void anUnknownKettleVersionFallsBackToThePluginsBuild() {
    assertEquals( "11.1.0.0-SNAPSHOT", PdiVersion.pick( () -> "Unknown", () -> "11.1.0.0-SNAPSHOT" ) );
    assertEquals( "11.1.0.0-SNAPSHOT", PdiVersion.pick( () -> null, () -> "11.1.0.0-SNAPSHOT" ) );
    assertEquals( "11.1.0.0-SNAPSHOT", PdiVersion.pick( () -> {
      throw new IllegalStateException();
    }, () -> "11.1.0.0-SNAPSHOT" ) );
  }

  @Test
  public void withNeitherItSaysUnknown() {
    assertEquals( "unknown", PdiVersion.pick( () -> "Unknown", () -> null ) );
  }
}
