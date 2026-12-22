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
