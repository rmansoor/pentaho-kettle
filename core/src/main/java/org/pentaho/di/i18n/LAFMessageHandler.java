/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/



package org.pentaho.di.i18n;

import java.text.MessageFormat;
import org.pentaho.di.laf.BasePropertyHandler;
import org.pentaho.di.laf.PropertyHandler;

/**
 * @author dhushon
 *
 */
public class LAFMessageHandler extends GlobalMessages {

  private static String replace = "org.pentaho.di";
  private static String replaceWith = null;
  private static int offset = -1;
  private static String replaceSysBundle = null;

  static {
    replaceWith = BasePropertyHandler.getProperty( "LAFpackage" );
  }

  // TODO: modify base class to include a mandatory accessor so that this singleton instantiation can be
  // TODO: better controlled
  public LAFMessageHandler() {
    super();
    reinit();
  }

  public static synchronized MessageHandler getInstance() {
    if ( GMinstance == null ) {
      GMinstance = new LAFMessageHandler();
    }
    return GMinstance;
  }

  protected void reinit() {
    replaceWith = BasePropertyHandler.getProperty( "LAFpackage" );
    replaceSysBundle = replacePackage( SYSTEM_BUNDLE_PACKAGE );
    offset = -1;
  }

  /**
   * CWBA-1501: the text a brand kit gives for a message key ({@code message.<key>=...} in the look-and-feel overlay),
   * or null when the kit does not replace it. Parameters are filled in only when there are some, so a name with an
   * apostrophe stays as typed.
   */
  private static String kitMessage( String key, Object... parameters ) {
    return format( BasePropertyHandler.getProperty( "message." + key ), parameters );
  }

  public static String kitMessage( PropertyHandler handler, String key, Object... parameters ) {
    return format( handler.getProperty( "message." + key ), parameters );
  }

  private static String format( String text, Object... parameters ) {
    if ( text == null || text.trim().isEmpty() ) {
      return null;
    }
    text = text.trim();
    return parameters == null || parameters.length == 0 ? text : MessageFormat.format( text, parameters );
  }

  /**
   * replace the application packagename target with ours for proper resolution e.g. replace org.pentaho.di.* with
   * pointers to new package structure
   *
   * @param packageName
   * @return
   */
  private String replacePackage( String packageName ) {
    // we haven't yet discovered the offset for the trim
    if ( offset < 0 ) {
      offset = packageName.indexOf( replace );
      if ( offset >= 0 ) {
        offset = replace.length();
      }
    }
    if ( replaceWith != null ) {
      return new String( replaceWith + packageName.substring( offset ) );
    }
    return packageName;
  }

  @Override
  protected String calculateString( String packageName, String key, Object[] parameters, Class<?> resourceClass ) {
    String kit = kitMessage( key, parameters );
    if ( kit != null ) {
      return kit;
    }
    if ( replaceWith != null ) {
      final String[] pkgNames = new String[] { replacePackage( packageName ), replaceSysBundle };
      final String string = super.calculateString( pkgNames, key, parameters, resourceClass );
      if ( !GlobalMessageUtil.isMissingKey( string ) ) {
        return string;
      }
    }

    final String[] pkgNames = new String[] { packageName, SYSTEM_BUNDLE_PACKAGE };
    return GlobalMessageUtil.calculateString( pkgNames, key, parameters, resourceClass, BUNDLE_NAME, false );
  }
}
