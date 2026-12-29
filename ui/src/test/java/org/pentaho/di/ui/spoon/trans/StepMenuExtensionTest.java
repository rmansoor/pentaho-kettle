// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.ui.spoon.trans;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

import org.junit.Test;
import org.pentaho.ui.xul.containers.XulMenupopup;

public class StepMenuExtensionTest {

  @Test
  public void constructorValuesAreReturned() {
    TransGraph graph = mock( TransGraph.class );
    XulMenupopup menu = mock( XulMenupopup.class );
    StepMenuExtension extension = new StepMenuExtension( graph, menu );
    assertSame( graph, extension.getTransGraph() );
    assertSame( menu, extension.getMenu() );
  }

  @Test
  public void settersReplaceValues() {
    StepMenuExtension extension = new StepMenuExtension( null, null );
    assertNull( extension.getTransGraph() );
    assertNull( extension.getMenu() );

    TransGraph graph = mock( TransGraph.class );
    XulMenupopup menu = mock( XulMenupopup.class );
    extension.setTransGraph( graph );
    extension.setMenu( menu );
    assertSame( graph, extension.getTransGraph() );
    assertSame( menu, extension.getMenu() );
  }
}
