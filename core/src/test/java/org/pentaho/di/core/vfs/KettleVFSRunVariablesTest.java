/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.core.vfs;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.apache.commons.vfs2.FileSystemOptions;
import org.junit.Test;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.vfs.configuration.KettleGenericFileSystemConfigBuilder;

/** CWBA-741: vfsc (Helix VFS connections) sees the step's own variables, where a worker run carries its grant. */
public class KettleVFSRunVariablesTest {

  private static Object variablesIn( String scheme ) throws Exception {
    Variables step = new Variables();
    step.setVariable( "HELIX_RUN_GRANT", "g-test" );
    FileSystemOptions opts = KettleVFS.getFileSystemOptions( scheme, scheme + "://Lake/in/orders.csv", step, null );
    Object seen = KettleGenericFileSystemConfigBuilder.getInstance().getVariableSpace( opts );
    return seen == null ? null : ( (Variables) seen ).getVariable( "HELIX_RUN_GRANT" );
  }

  @Test
  public void vfscGetsTheStepsVariables() throws Exception {
    assertSame( "g-test", variablesIn( "vfsc" ) );
  }

  @Test
  public void otherSchemesStillDoNot() throws Exception {
    assertNull( variablesIn( "file" ) );
  }
}
