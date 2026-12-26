/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/

package org.pentaho.di.plugins.helixvfs;

import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.util.StringUtil;
import org.pentaho.di.core.variables.VariableSpace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * How a connection's secret fields are kept and used.
 * <ul>
 *   <li>A secret that uses a variable ({@code ${MY_SECRET}}, for example one that the Load Secrets job entry sets) is a
 *   reference: it is saved as written and resolved with the variables of whatever uses the connection.</li>
 *   <li>A secret typed in is saved only when PDI's AES password encoder is the one configured.</li>
 * </ul>
 */
public final class SecretStorage {

  /** The prefix of a value encoded by PDI's AES password encoder. */
  static final String AES_PREFIX = "AES ";

  /** Under the secret fields of the connection dialog. */
  public static final String HINT = "Secrets: enter a variable such as ${MY_SECRET} (saved as written, resolved when "
    + "the connection is used, for example from kettle.properties or the Load Secrets job entry). A secret typed in "
    + "is saved only with PDI's AES password encoder.";

  /** At the top of the dialog for a connection that keeps its secrets as earlier versions of the plugin did. */
  public static final String EARLIER_NOTICE = "This connection keeps its secrets as earlier versions of the plugin "
    + "did. It still works; save it again to store each secret in its own field, as a variable or with the AES encoder.";

  private SecretStorage() {
  }

  /** Whether PDI encodes passwords with its AES encoder, so that a secret typed in may be saved. */
  public static boolean aesEncoderOn() {
    try {
      String probe = Encr.encryptPasswordIfNotUsingVariables( "helix-vfs-probe" );
      return probe != null && probe.startsWith( AES_PREFIX );
    } catch ( RuntimeException e ) {
      return false;
    }
  }

  /** Whether a secret's value uses a variable: then it is saved as written and resolved when used. */
  public static boolean isReference( String value ) {
    if ( value == null || value.isEmpty() ) {
      return false;
    }
    List<String> used = new ArrayList<>();
    StringUtil.getUsedVariables( value, used, true );
    return !used.isEmpty();
  }

  /** The secrets in {@code secrets} that are typed in, not references. */
  static List<String> typedIn( Map<String, String> secrets ) {
    List<String> out = new ArrayList<>();
    secrets.forEach( ( name, value ) -> {
      if ( value != null && !value.isEmpty() && !isReference( value ) ) {
        out.add( name );
      }
    } );
    return out;
  }

  /** Why the secrets {@code names} can't be saved as typed in, and what to do instead. */
  static String refusal( List<String> names ) {
    String which = names.size() == 1 ? "'" + names.get( 0 ) + "' is"
      : "'" + String.join( "', '", names.subList( 0, names.size() - 1 ) ) + "' and '" + names.get( names.size() - 1 ) + "' are";
    return which + " typed in, and PDI's AES password encoder is not turned on, so PDI won't save " + ( names.size() == 1 ? "it" : "them" ) + ". "
      + "Enter a variable instead, such as ${MY_SECRET}: it is saved as written and resolved when the connection is "
      + "used (from kettle.properties, the environment, a parameter, or the Load Secrets job entry). Or turn on the AES "
      + "encoder: list it in classes/kettle-password-encoder-plugins.xml (it is there, commented out), and set "
      + "KETTLE_PASSWORD_ENCODER_PLUGIN=AES and KETTLE_AES_KEY_FILE in kettle.properties.";
  }

  /**
   * The secrets with their references resolved in {@code space}.
   *
   * @throws IllegalStateException naming the secret (never its value) when its variable isn't set in {@code space}
   */
  static Map<String, String> resolve( Map<String, String> secrets, VariableSpace space ) {
    Map<String, String> out = new LinkedHashMap<>();
    secrets.forEach( ( name, value ) -> {
      String v = value;
      if ( isReference( value ) ) {
        v = space == null ? value : space.environmentSubstitute( value );
        if ( isReference( v ) ) {
          throw new IllegalStateException( "the variable in '" + name + "' is not set here." );
        }
      }
      out.put( name, v );
    } );
    return out;
  }
}
