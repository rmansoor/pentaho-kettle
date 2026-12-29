// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.ui.core.dialog;

import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.pentaho.di.i18n.BaseMessages;
import org.pentaho.di.ui.core.PropsUI;
import org.pentaho.di.ui.core.gui.GUIResource;

/**
 * A modal message dialog with an icon, a wrapped message and a single button that closes it. The width of the dialog
 * and of the button can be set. {@link #open()} returns 0.
 */
public class SimpleMessageDialog extends MessageDialog {

  protected static Class<?> PKG = SimpleMessageDialog.class; // for i18n purposes, needed by Translator2!!

  public static final int BUTTON_WIDTH = 65;
  public static final int DEFULT_WIDTH = 450;

  /** Space the message area keeps around the message text and the icon, in pixels. */
  private static final int MESSAGE_MARGIN = 50;

  private final int width;
  private final int buttonWidth;

  public SimpleMessageDialog( Shell parentShell, String title, String message, int dialogType ) {
    this( parentShell, title, message, dialogType, BaseMessages.getString( PKG, "System.Button.OK" ) );
  }

  public SimpleMessageDialog( Shell parentShell, String title, String message, int dialogType,
                              String closeButtonLabel ) {
    this( parentShell, title, message, dialogType, closeButtonLabel, DEFULT_WIDTH, BUTTON_WIDTH );
  }

  public SimpleMessageDialog( Shell parentShell, String title, String message, int dialogType,
                              String closeButtonLabel, int width, int buttonWidth ) {
    super( parentShell, title, null, message, dialogType, new String[] { closeButtonLabel }, 0 );
    this.width = width;
    this.buttonWidth = buttonWidth;
  }

  @Override
  protected void configureShell( Shell shell ) {
    super.configureShell( shell );
    shell.setImage( GUIResource.getInstance().getImageSpoon() );
    PropsUI.getInstance().setLook( shell );
  }

  @Override
  public void create() {
    super.create();
    Button button = getButton( 0 );
    if ( button != null ) {
      Object layoutData = button.getLayoutData();
      GridData gridData;
      if ( layoutData instanceof GridData ) {
        gridData = (GridData) layoutData;
      } else {
        gridData = new GridData( SWT.END, SWT.CENTER, false, false );
        button.setLayoutData( gridData );
      }
      gridData.widthHint = buttonWidth;
      gridData.horizontalAlignment = SWT.END;
    }
    wrapMessage( getShell() );
  }

  /** Makes the message label wrap at a width that fits the dialog width. */
  private void wrapMessage( Composite composite ) {
    int iconWidth = 0;
    Label message = null;
    for ( Control child : composite.getChildren() ) {
      if ( child instanceof Label ) {
        Label label = (Label) child;
        if ( ( label.getStyle() & SWT.WRAP ) != 0 ) {
          message = label;
        } else if ( label.getImage() != null ) {
          iconWidth = label.getImage().getBounds().width;
        }
      } else if ( child instanceof Composite ) {
        wrapMessage( (Composite) child );
      }
    }
    if ( message != null && message.getLayoutData() instanceof GridData ) {
      ( (GridData) message.getLayoutData() ).widthHint = Math.max( 50, width - iconWidth - MESSAGE_MARGIN );
    }
  }

  @Override
  protected void handleShellCloseEvent() {
    super.handleShellCloseEvent();
    // Closing the window counts the same as pressing the button.
    setReturnCode( 0 );
  }

  @Override
  protected void constrainShellSize() {
    Shell shell = getShell();
    Point size = shell.computeSize( width, SWT.DEFAULT, true );
    size.x = width;

    Rectangle area = shell.getMonitor().getClientArea();
    Shell parent = getParentShell();
    Rectangle bounds = parent != null ? parent.getBounds() : area;

    int x = bounds.x + ( bounds.width - size.x ) / 2;
    int y = bounds.y + ( bounds.height - size.y ) / 2;

    // Keep the dialog fully on screen
    size.x = Math.min( size.x, area.width );
    size.y = Math.min( size.y, area.height );
    x = Math.max( area.x, Math.min( x, area.x + area.width - size.x ) );
    y = Math.max( area.y, Math.min( y, area.y + area.height - size.y ) );

    shell.setBounds( x, y, size.x, size.y );
  }
}
