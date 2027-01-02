// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.platform;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Registers objects (for example lineage analyzers) with the Pentaho platform's object registry when the platform is
 * present, and does nothing when it is not.
 *
 * <p>Plugins used to call {@code PentahoSystem.registerObject} directly, which made them depend on
 * pentaho-platform-core at build time. This class finds {@code PentahoSystem} at run time instead, so the plugins
 * build and run without it. Inside a Pentaho server the platform's class is visible to the plugin class loader and the
 * call goes through as before.</p>
 */
public final class PlatformObjects {

  static final String SYSTEM_CLASS = "org.pentaho.platform.engine.core.system.PentahoSystem";
  static final String REGISTER_METHOD = "registerObject";

  private PlatformObjects() {
  }

  /**
   * Registers {@code object} with the platform if the platform is on the class path.
   *
   * @param object the object to register; {@code null} is ignored
   * @return {@code true} if the platform was found and the object was handed to it, {@code false} otherwise
   * @throws IllegalStateException if the platform was found but refused the object
   */
  public static boolean register( Object object ) {
    return register( object, SYSTEM_CLASS );
  }

  static boolean register( Object object, String systemClassName ) {
    if ( object == null ) {
      return false;
    }
    Method method = findRegisterMethod( systemClassName, object.getClass().getClassLoader() );
    if ( method == null ) {
      return false;
    }
    try {
      method.invoke( null, object );
      return true;
    } catch ( InvocationTargetException e ) {
      throw new IllegalStateException( "The platform refused to register " + object.getClass().getName(),
        e.getCause() );
    } catch ( IllegalAccessException e ) {
      throw new IllegalStateException( "Cannot call " + systemClassName + "." + REGISTER_METHOD, e );
    }
  }

  private static Method findRegisterMethod( String systemClassName, ClassLoader objectLoader ) {
    ClassLoader[] loaders = {
      objectLoader, Thread.currentThread().getContextClassLoader(), PlatformObjects.class.getClassLoader() };
    for ( ClassLoader loader : loaders ) {
      if ( loader == null ) {
        continue;
      }
      try {
        Class<?> system = Class.forName( systemClassName, true, loader );
        return system.getMethod( REGISTER_METHOD, Object.class );
      } catch ( ClassNotFoundException | NoSuchMethodException | LinkageError e ) {
        // not on this loader; try the next one
      }
    }
    return null;
  }
}
