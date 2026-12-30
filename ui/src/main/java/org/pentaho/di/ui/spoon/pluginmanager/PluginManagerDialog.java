/*! ******************************************************************************
 *
 * Pentaho Data Integration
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

package org.pentaho.di.ui.spoon.pluginmanager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.MessageBox;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.TabFolder;
import org.eclipse.swt.widgets.TabItem;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.pentaho.di.i18n.BaseMessages;
import org.pentaho.di.ui.core.PropsUI;

/**
 * Tools > Plugin Manager in the designer (CWDI-363): the plugins of this PDI with their license state, the updates and
 * plugins the catalog offers, and the changes waiting for the next start. All the work is in
 * {@link PluginManagerModel}; this class only shows it. Commands run off the UI thread, one at a time, and can be
 * cancelled.
 */
public class PluginManagerDialog {
  private static final Class<?> PKG = PluginManagerDialog.class;

  private final Shell parent;
  private final PluginManagerModel model;
  private final PropsUI props = PropsUI.getInstance();

  private Shell shell;
  private Table installed;
  private Table pending;
  private Table updates;
  private Table available;
  private Button beta;
  private Label catalogLine;
  private Label status;
  private Button cancelRun;
  private Composite linkForm;
  private Text portal;
  private Text token;
  private final List<Control> busyControls = new java.util.ArrayList<>();
  private PluginManagerModel.Listing listing;
  private PluginManagerModel.Catalog catalog;
  private PdiPluginsRunner.Cancel running;

  /** A control that is disabled while a command runs. */
  private interface Control {
    void setEnabled( boolean b );
  }

  public PluginManagerDialog( Shell parent, PluginManagerModel model ) {
    this.parent = parent;
    this.model = model;
  }

  private static String m( String key, Object... args ) {
    return BaseMessages.getString( PKG, "PluginManager." + key, toStrings( args ) );
  }

  private static String[] toStrings( Object[] args ) {
    String[] s = new String[ args.length ];
    for ( int i = 0; i < args.length; i++ ) {
      s[ i ] = String.valueOf( args[ i ] );
    }
    return s;
  }

  public void open() {
    shell = new Shell( parent, SWT.DIALOG_TRIM | SWT.RESIZE | SWT.APPLICATION_MODAL );
    shell.setText( m( "Title" ) );
    shell.setLayout( new GridLayout( 1, false ) );
    props.setLook( shell );

    Label note = label( shell, m( "AppliesAtNextStart" ) );
    note.setLayoutData( new GridData( SWT.FILL, SWT.TOP, true, false ) );

    TabFolder tabs = new TabFolder( shell, SWT.NONE );
    tabs.setLayoutData( new GridData( SWT.FILL, SWT.FILL, true, true ) );
    props.setLook( tabs );
    installedTab( tabs );
    updatesTab( tabs );
    availableTab( tabs );

    Composite bottom = new Composite( shell, SWT.NONE );
    bottom.setLayout( new GridLayout( 3, false ) );
    bottom.setLayoutData( new GridData( SWT.FILL, SWT.BOTTOM, true, false ) );
    props.setLook( bottom );
    status = label( bottom, "" );
    status.setLayoutData( new GridData( SWT.FILL, SWT.CENTER, true, false ) );
    cancelRun = button( bottom, m( "CancelRun" ), () -> {
      if ( running != null ) {
        running.cancel();
      }
    } );
    cancelRun.setEnabled( false );
    button( bottom, m( "Close" ), shell::dispose );

    shell.setSize( 900, 620 );
    shell.open();
    refresh();
    Display d = parent.getDisplay();
    while ( !shell.isDisposed() ) {
      if ( !d.readAndDispatch() ) {
        d.sleep();
      }
    }
  }

  private void installedTab( TabFolder tabs ) {
    Composite c = tab( tabs, m( "Installed" ) );
    installed = table( c, m( "Plugin" ), m( "Version" ), m( "License" ), m( "Folder" ) );
    Composite buttons = row( c );
    busy( button( buttons, m( "InstallFromFile" ), this::installFromFile ) );
    label( c, m( "Waiting" ) );
    pending = table( c, m( "Plugin" ), m( "Change" ), m( "Version" ) );
    Composite wb = row( c );
    busy( button( wb, m( "CancelChange" ), this::cancelChange ) );
  }

  private void updatesTab( TabFolder tabs ) {
    Composite c = tab( tabs, m( "Updates" ) );
    catalogLine = label( c, "" );
    catalogLine.setLayoutData( new GridData( SWT.FILL, SWT.TOP, true, false ) );
    linkForm( c );
    updates = table( c, m( "Plugin" ), m( "InstalledVersion" ), m( "NewVersion" ), m( "Notes" ) );
    busy( button( row( c ), m( "Update" ), () -> installOffer( updates ) ) );
  }

  private void availableTab( TabFolder tabs ) {
    Composite c = tab( tabs, m( "Available" ) );
    beta = new Button( c, SWT.CHECK );
    beta.setText( m( "IncludeBeta" ) );
    props.setLook( beta );
    beta.addListener( SWT.Selection, e -> readCatalog() );
    available = table( c, m( "Plugin" ), m( "Version" ), m( "Channel" ), m( "Notes" ) );
    busy( button( row( c ), m( "Install" ), () -> installOffer( available ) ) );
  }

  private void linkForm( Composite c ) {
    linkForm = new Composite( c, SWT.NONE );
    linkForm.setLayout( new GridLayout( 2, false ) );
    linkForm.setLayoutData( new GridData( SWT.FILL, SWT.TOP, true, false ) );
    props.setLook( linkForm );
    Label intro = label( linkForm, m( "NotLinked" ) );
    intro.setLayoutData( new GridData( SWT.FILL, SWT.TOP, true, false, 2, 1 ) );
    label( linkForm, m( "PortalAddress" ) );
    portal = new Text( linkForm, SWT.BORDER | SWT.SINGLE );
    portal.setLayoutData( new GridData( SWT.FILL, SWT.CENTER, true, false ) );
    props.setLook( portal );
    label( linkForm, m( "LinkToken" ) );
    token = new Text( linkForm, SWT.BORDER | SWT.SINGLE | SWT.PASSWORD );
    token.setLayoutData( new GridData( SWT.FILL, SWT.CENTER, true, false ) );
    props.setLook( token );
    new Label( linkForm, SWT.NONE );
    busy( button( linkForm, m( "Link" ), this::link ) );
    linkForm.setVisible( false );
    ( (GridData) linkForm.getLayoutData() ).exclude = true;
  }

  // ---- actions ----

  private void refresh() {
    work( m( "Reading" ), c -> model.list( c ), l -> {
      listing = l;
      showListing();
      readCatalog();
    } );
  }

  private void readCatalog() {
    boolean b = beta.getSelection();
    work( m( "ReadingCatalog" ), c -> model.catalog( b, c ), cat -> {
      catalog = cat;
      showCatalog();
    } );
  }

  private void installFromFile() {
    FileDialog fd = new FileDialog( shell, SWT.OPEN );
    fd.setFilterExtensions( new String[] { "*.hpk", "*" } );
    String f = fd.open();
    if ( f == null ) {
      return;
    }
    Path file = Path.of( f );
    String name = file.getFileName().toString();
    boolean upgrade = listing != null && listing.plugins().stream().anyMatch( p -> p.managed() && p.id() != null
      && name.startsWith( p.id() + "-" ) );
    work( m( "Staging", name ), c -> model.installFile( file, upgrade, c ), this::afterChange );
  }

  private void installOffer( Table t ) {
    int i = t.getSelectionIndex();
    List<PluginManagerModel.Offer> list = t == updates ? catalog.updates() : catalog.available();
    if ( i < 0 || i >= list.size() || list.get( i ).version() == null ) {
      return;
    }
    PluginManagerModel.Offer o = list.get( i );
    work( m( "Staging", o.id() + " " + o.version() ), c -> model.installFromCatalog( o, c ), this::afterChange );
  }

  private void cancelChange() {
    int i = pending.getSelectionIndex();
    if ( listing == null || i < 0 || i >= listing.pending().size() ) {
      return;
    }
    String id = listing.pending().get( i ).id();
    work( m( "Cancelling", id ), c -> model.cancel( id, c ), this::afterChange );
  }

  private void link() {
    String address = portal.getText();
    char[] secret = token.getText().toCharArray();
    token.setText( "" );
    work( m( "Linking" ), c -> model.link( address, secret, c ), this::afterChange );
  }

  private void afterChange( PluginManagerModel.Outcome o ) {
    if ( o.ok() ) {
      status.setText( m( "Done" ) );
      refresh();
    } else {
      status.setText( "" );
      MessageBox mb = new MessageBox( shell, SWT.OK | SWT.ICON_ERROR );
      mb.setText( m( "Title" ) );
      mb.setMessage( o.message() );
      mb.open();
      refresh();
    }
  }

  // ---- showing ----

  private void showListing() {
    installed.removeAll();
    for ( PluginManagerModel.Installed p : listing.plugins() ) {
      TableItem it = new TableItem( installed, SWT.NONE );
      it.setText( new String[] { p.managed() ? p.name() + " (" + p.id() + ")" : m( "NotManaged" ),
        p.version() == null ? "" : p.version(), p.licenseState() == null ? "" : m( "License." + p.licenseState() ),
        p.folder() } );
    }
    pending.removeAll();
    for ( PluginManagerModel.Pending p : listing.pending() ) {
      TableItem it = new TableItem( pending, SWT.NONE );
      it.setText( new String[] { p.id(), p.action(), p.version() == null ? "" : p.version() } );
    }
    pack( installed );
    pack( pending );
  }

  private void showCatalog() {
    boolean showForm = !catalog.linked();
    linkForm.setVisible( showForm );
    ( (GridData) linkForm.getLayoutData() ).exclude = !showForm;
    if ( !catalog.linked() ) {
      catalogLine.setText( "" );
    } else if ( catalog.problem() != null ) {
      catalogLine.setText( m( "CatalogProblem", catalog.problem() ) );
    } else {
      String from = "mirror".equals( catalog.source() ) ? m( "FromMirror", catalog.address() )
        : m( "FromPortal", catalog.address() );
      String age = catalog.ageDays() == null ? "" : " " + m( "Age", catalog.ageDays() );
      String warnings = catalog.warnings().isEmpty() ? "" : "\n" + String.join( "\n", catalog.warnings() );
      catalogLine.setText( from + age + warnings );
    }
    fill( updates, catalog.updates(), true );
    fill( available, catalog.available(), false );
    linkForm.getParent().layout( true, true );
  }

  private void fill( Table t, List<PluginManagerModel.Offer> offers, boolean isUpdate ) {
    t.removeAll();
    for ( PluginManagerModel.Offer o : offers ) {
      TableItem it = new TableItem( t, SWT.NONE );
      String notes = o.newerVersion() == null ? "" : m( "NewerNotHere", o.newerVersion(), o.newerNotHere() );
      it.setText( isUpdate
        ? new String[] { o.name(), o.installed(), o.version() == null ? "" : o.version(), notes }
        : new String[] { o.name(), o.version() == null ? "" : o.version(), o.channel() == null ? "" : o.channel(),
          notes } );
    }
    pack( t );
  }

  // ---- running commands off the UI thread ----

  private interface Step<T> {
    T run( PdiPluginsRunner.Cancel cancel ) throws IOException;
  }

  private <T> void work( String what, Step<T> step, Consumer<T> done ) {
    if ( running != null ) {
      return;
    }
    PdiPluginsRunner.Cancel c = new PdiPluginsRunner.Cancel();
    running = c;
    status.setText( what );
    busyControls.forEach( b -> b.setEnabled( false ) );
    cancelRun.setEnabled( true );
    Display d = shell.getDisplay();
    Thread t = new Thread( () -> {
      T result = null;
      String failure = null;
      try {
        result = step.run( c );
      } catch ( IOException | RuntimeException e ) {
        failure = e.getMessage() == null ? e.toString() : e.getMessage();
      }
      T r = result;
      String f = failure;
      d.asyncExec( () -> {
        if ( shell.isDisposed() ) {
          return;
        }
        running = null;
        cancelRun.setEnabled( false );
        busyControls.forEach( b -> b.setEnabled( true ) );
        if ( f != null ) {
          status.setText( m( "Failed", f ) );
        } else {
          status.setText( "" );
          done.accept( r );
        }
      } );
    }, "plugin-manager" );
    t.setDaemon( true );
    t.start();
  }

  // ---- widgets ----

  private Composite tab( TabFolder tabs, String title ) {
    TabItem item = new TabItem( tabs, SWT.NONE );
    item.setText( title );
    Composite c = new Composite( tabs, SWT.NONE );
    c.setLayout( new GridLayout( 1, false ) );
    props.setLook( c );
    item.setControl( c );
    return c;
  }

  private Table table( Composite c, String... columns ) {
    Table t = new Table( c, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE );
    t.setHeaderVisible( true );
    t.setLinesVisible( true );
    t.setLayoutData( new GridData( SWT.FILL, SWT.FILL, true, true ) );
    props.setLook( t );
    for ( String col : columns ) {
      TableColumn tc = new TableColumn( t, SWT.LEFT );
      tc.setText( col );
      tc.setWidth( 180 );
    }
    return t;
  }

  private static void pack( Table t ) {
    for ( TableColumn c : t.getColumns() ) {
      c.pack();
    }
  }

  private Composite row( Composite c ) {
    Composite r = new Composite( c, SWT.NONE );
    r.setLayout( new GridLayout( 4, false ) );
    props.setLook( r );
    return r;
  }

  private Label label( Composite c, String text ) {
    Label l = new Label( c, SWT.WRAP );
    l.setText( text );
    props.setLook( l );
    return l;
  }

  private Button button( Composite c, String text, Runnable action ) {
    Button b = new Button( c, SWT.PUSH );
    b.setText( text );
    props.setLook( b );
    b.addListener( SWT.Selection, e -> action.run() );
    return b;
  }

  private void busy( Button b ) {
    busyControls.add( b::setEnabled );
  }
}
