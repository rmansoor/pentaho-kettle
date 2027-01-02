/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.CCombo;
import org.eclipse.swt.layout.FormAttachment;
import org.eclipse.swt.layout.FormData;
import org.eclipse.swt.layout.FormLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.pentaho.di.connections.vfs.VFSDetailsComposite;
import org.pentaho.di.core.Const;
import org.pentaho.di.ui.core.PropsUI;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The details part of PDI's connection dialog for a cloud storage connection. The fields come from the chosen
 * provider ({@link VfsProvider#fields()}), so a provider the library adds later needs no change here. Secret fields
 * are masked; what is typed goes into the details at once. A secret may be a variable; one typed in is refused
 * without PDI's AES password encoder ({@link #validate()}, {@link SecretStorage}).
 */
public class CloudStorageComposite implements VFSDetailsComposite {

  private static final int WIDTH = 360;

  private final CloudStorageDetails details;
  private final Composite parent;
  private final PropsUI props;

  private CCombo wType;
  private Text wContainer;
  private Text wPrefix;
  private CCombo wAuth;
  private Composite wFields;
  private final Map<String, Control> fieldControls = new LinkedHashMap<>();
  private final List<VfsProvider> providers = StorageTypes.all();

  CloudStorageComposite( CloudStorageDetails details, Composite parent, PropsUI props ) {
    this.details = details;
    this.parent = parent;
    this.props = props;
  }

  static CloudStorageComposite openIn( CloudStorageDetails details, Object parent, Object props ) {
    if ( parent instanceof Composite && props instanceof PropsUI ) {
      CloudStorageComposite c = new CloudStorageComposite( details, (Composite) parent, (PropsUI) props );
      c.open();
      return c;
    }
    return null;
  }

  @Override
  public Object open() {
    FormLayout layout = new FormLayout();
    layout.marginWidth = Const.FORM_MARGIN;
    layout.marginHeight = Const.FORM_MARGIN;
    parent.setLayout( layout );

    Control top = null;
    if ( details.hasEarlierSecrets() ) {
      Label notice = new Label( parent, SWT.LEFT | SWT.WRAP );
      notice.setText( SecretStorage.EARLIER_NOTICE );
      FormData nd = new FormData();
      nd.left = new FormAttachment( 0, 0 );
      nd.top = new FormAttachment( 0, Const.MARGIN );
      nd.width = WIDTH;
      notice.setLayoutData( nd );
      look( notice );
      top = notice;
    }
    Label type = label( parent, "Storage", top );
    wType = new CCombo( parent, SWT.BORDER | SWT.READ_ONLY );
    for ( VfsProvider p : providers ) {
      wType.add( p.label() );
    }
    place( wType, type );
    int selected = indexOf( details.getStorageType() );
    if ( selected < 0 && !providers.isEmpty() ) {
      selected = 0;
      details.setStorageType( providers.get( 0 ).type() );
    }
    if ( selected >= 0 ) {
      wType.select( selected );
    }

    Label container = label( parent, "Bucket, container or share", wType );
    wContainer = new Text( parent, SWT.SINGLE | SWT.BORDER );
    wContainer.setText( Const.NVL( details.getContainer(), "" ) );
    place( wContainer, container );

    Label prefix = label( parent, "Folder inside it (optional)", wContainer );
    wPrefix = new Text( parent, SWT.SINGLE | SWT.BORDER );
    wPrefix.setText( Const.NVL( details.getPrefix(), "" ) );
    place( wPrefix, prefix );

    Label auth = label( parent, "Authentication", wPrefix );
    wAuth = new CCombo( parent, SWT.BORDER | SWT.READ_ONLY );
    place( wAuth, auth );

    wFields = new Composite( parent, SWT.NONE );
    wFields.setLayout( new FormLayout() );
    FormData fd = new FormData();
    fd.top = new FormAttachment( wAuth, Const.MARGIN );
    fd.left = new FormAttachment( 0, 0 );
    fd.right = new FormAttachment( 100, 0 );
    wFields.setLayoutData( fd );
    look( wFields );

    wType.addListener( SWT.Selection, e -> {
      int i = wType.getSelectionIndex();
      if ( i >= 0 ) {
        details.setStorageType( providers.get( i ).type() );
        details.setAuthMethod( null );
        details.settingsMap( Map.of() );
        details.secretsMap( Map.of() );
        rebuild();
      }
    } );
    wContainer.addListener( SWT.Modify, e -> details.setContainer( wContainer.getText().trim() ) );
    wPrefix.addListener( SWT.Modify, e -> details.setPrefix( wPrefix.getText().trim() ) );
    wAuth.addListener( SWT.Selection, e -> {
      VfsProvider p = provider();
      if ( p != null && wAuth.getSelectionIndex() >= 0 ) {
        details.setAuthMethod( p.authMethods().get( wAuth.getSelectionIndex() ) );
      }
      rebuildFields();
    } );

    rebuild();
    return this;
  }

  /** What the sign-in methods are called in the dialog; a method not named here shows its id. */
  static final Map<String, String> AUTH_LABELS = Map.of(
    "keys", "Access key and secret key",
    "iam", "Default credentials (IAM role or environment)",
    "sharedKey", "Account key",
    "sas", "SAS token",
    "servicePrincipal", "Service principal (Microsoft Entra ID)",
    "serviceAccount", "Service account key",
    "password", "User name and password (NTLM)" );

  /**
   * Choices of a setting that the provider checks but doesn't list (vfs 0.2.0), offered as a list: SMB's encryption
   * (CWBA-1046).
   */
  static final Map<String, List<String>> LISTED_HERE = Map.of( "smb.encryption", List.of( "when available", "required" ) );

  /** CWBA-1046: what a Samba share needs, shown under an SMB connection's fields (vfs-smb README). */
  static final String SAMBA_NOTE = "On a Samba server, set follow symlinks = no and wide links = no on the share. Samba "
    + "follows a symbolic link on the server itself and shows every client the file it leads to, so no client can tell a "
    + "link from a file: without these settings a link in the share can lead outside this connection's folder. Windows "
    + "shares need no setting; links there are checked.";

  static final String SHARE_TIP = "The share: \\\\server\\share or //server/share. Folders in it go in the next field.";

  static List<String> choicesOf( VfsProvider p, VfsField f ) {
    return f.type() == VfsField.Type.BOOLEAN ? List.of( "true", "false" )
      : !f.choices().isEmpty() ? f.choices() : LISTED_HERE.getOrDefault( p.type() + "." + f.name(), List.of() );
  }

  static String authLabel( String method ) {
    return AUTH_LABELS.getOrDefault( method, method );
  }

  private void rebuild() {
    VfsProvider p = provider();
    wContainer.setToolTipText( p != null && StorageTypes.SMB.equals( p.type() ) ? SHARE_TIP : null );
    wAuth.removeAll();
    if ( p != null ) {
      for ( String m : p.authMethods() ) {
        wAuth.add( authLabel( m ) );
      }
      String method = details.getAuthMethod();
      int i = method == null ? 0 : Math.max( 0, p.authMethods().indexOf( method ) );
      wAuth.select( i );
      details.setAuthMethod( p.authMethods().get( i ) );
    }
    rebuildFields();
  }

  private void rebuildFields() {
    for ( Control c : wFields.getChildren() ) {
      c.dispose();
    }
    fieldControls.clear();
    VfsProvider p = provider();
    if ( p != null ) {
      Control above = null;
      Map<String, String> settings = details.settingsMap();
      Map<String, String> secrets = details.secretsMap();
      for ( VfsField f : p.fields() ) {
        if ( !f.appliesTo( details.getAuthMethod() ) ) {
          continue;
        }
        Label l = label( wFields, f.label() + ( f.required() ? " *" : "" ), above );
        String value = f.secret() ? secrets.get( f.name() ) : settings.get( f.name() );
        Control c;
        List<String> choices = choicesOf( p, f );
        if ( f.type() == VfsField.Type.CHOICE || !choices.isEmpty() ) {
          CCombo combo = new CCombo( wFields, SWT.BORDER | SWT.READ_ONLY );
          combo.add( "" );
          for ( String choice : choices ) {
            combo.add( choice );
          }
          combo.setText( Const.NVL( value, Const.NVL( f.defaultValue(), "" ) ) );
          combo.addListener( SWT.Selection, e -> store() );
          c = combo;
        } else {
          int style = SWT.BORDER | ( f.type() == VfsField.Type.TEXT ? SWT.MULTI | SWT.V_SCROLL | SWT.WRAP : SWT.SINGLE )
            | ( f.secret() && f.type() != VfsField.Type.TEXT ? SWT.PASSWORD : 0 );
          Text t = new Text( wFields, style );
          t.setText( Const.NVL( value, "" ) );
          if ( f.help() != null ) {
            t.setToolTipText( f.help() );
          }
          t.addListener( SWT.Modify, e -> store() );
          c = t;
        }
        place( c, l );
        if ( f.type() == VfsField.Type.TEXT ) {
          ( (FormData) c.getLayoutData() ).height = 80;
        }
        fieldControls.put( f.name(), c );
        above = c;
      }
      if ( p.fields().stream().anyMatch( f -> f.secret() && f.appliesTo( details.getAuthMethod() ) ) ) {
        Label hint = new Label( wFields, SWT.LEFT | SWT.WRAP );
        hint.setText( SecretStorage.HINT );
        FormData hd = new FormData();
        hd.left = new FormAttachment( 0, 0 );
        hd.top = above == null ? new FormAttachment( 0, Const.MARGIN ) : new FormAttachment( above, Const.MARGIN * 2 );
        hd.width = WIDTH;
        hint.setLayoutData( hd );
        look( hint );
        above = hint;
      }
      if ( StorageTypes.SMB.equals( p.type() ) ) {
        Label note = new Label( wFields, SWT.LEFT | SWT.WRAP );
        note.setText( SAMBA_NOTE );
        FormData nd = new FormData();
        nd.left = new FormAttachment( 0, 0 );
        nd.top = above == null ? new FormAttachment( 0, Const.MARGIN ) : new FormAttachment( above, Const.MARGIN * 2 );
        nd.width = WIDTH;
        note.setLayoutData( nd );
        look( note );
      }
    }
    wFields.layout( true, true );
    parent.layout( true, true );
  }

  /** Copies the fields into the details: settings and secrets apart. */
  private void store() {
    VfsProvider p = provider();
    if ( p == null ) {
      return;
    }
    Map<String, String> settings = new LinkedHashMap<>();
    Map<String, String> secrets = new LinkedHashMap<>();
    for ( VfsField f : p.fields() ) {
      Control c = fieldControls.get( f.name() );
      if ( c == null ) {
        continue;
      }
      String v = c instanceof Text ? ( (Text) c ).getText() : ( (CCombo) c ).getText();
      v = f.secret() ? v : v.trim();
      ( f.secret() ? secrets : settings ).put( f.name(), v );
    }
    details.settingsMap( settings );
    details.secretsMap( secrets );
  }

  private VfsProvider provider() {
    return StorageTypes.of( details.getStorageType() ).orElse( null );
  }

  private int indexOf( String type ) {
    for ( int i = 0; i < providers.size(); i++ ) {
      if ( providers.get( i ).type().equals( type ) ) {
        return i;
      }
    }
    return -1;
  }

  private Label label( Composite on, String text, Control above ) {
    Label l = new Label( on, SWT.LEFT );
    l.setText( text );
    FormData fd = new FormData();
    fd.left = new FormAttachment( 0, 0 );
    fd.top = above == null ? new FormAttachment( 0, Const.MARGIN ) : new FormAttachment( above, Const.MARGIN * 2 );
    l.setLayoutData( fd );
    look( l );
    return l;
  }

  private void place( Control c, Label label ) {
    FormData fd = new FormData();
    fd.left = new FormAttachment( 0, 0 );
    fd.top = new FormAttachment( label, Const.MARGIN );
    fd.width = WIDTH;
    c.setLayoutData( fd );
    look( c );
  }

  private void look( Control c ) {
    if ( props != null ) {
      props.setLook( c );
    }
  }

  @Override
  public void close() {
    if ( wFields != null && !wFields.isDisposed() ) {
      wFields.dispose();
    }
  }

  @Override
  public String validate() {
    store();
    List<String> problems = new ArrayList<>( CloudStorageConnectionProvider.problems( details ) );
    return problems.isEmpty() ? null : String.join( "\n", problems );
  }
}
