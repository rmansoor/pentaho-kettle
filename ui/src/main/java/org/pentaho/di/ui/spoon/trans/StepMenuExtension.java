// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.ui.spoon.trans;

import org.pentaho.ui.xul.containers.XulMenupopup;

/**
 * Payload of the {@code TransStepRightClick} extension point: the transformation graph and the right-click menu of a
 * step. Extension points may add items to the menu or replace it.
 */
public class StepMenuExtension {
  private TransGraph transGraph;
  private XulMenupopup menu;

  public StepMenuExtension( TransGraph transGraph, XulMenupopup menu ) {
    this.transGraph = transGraph;
    this.menu = menu;
  }

  public TransGraph getTransGraph() {
    return transGraph;
  }

  public void setTransGraph( TransGraph transGraph ) {
    this.transGraph = transGraph;
  }

  public XulMenupopup getMenu() {
    return menu;
  }

  public void setMenu( XulMenupopup menu ) {
    this.menu = menu;
  }
}
