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

package org.pentaho.di.core.plugins;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.util.EnvUtil;
import org.pentaho.di.core.util.Utils;

/**
 * Applies the plugin changes the Plugin Manager staged (pdi-plugins, Tray, later the designer) before Kettle scans its
 * plugin folders, so Spoon, Pan, Kitchen and Carte start with them (CWDI-361). A change is staged in
 * {@code <plugin folder>/.plugin-manager/}; Kettle skips that folder when it looks for plugins (it holds a
 * {@code .kettle-ignore} file).
 *
 * <p>The work is done by helix-plugin-core ({@code org.pentaho.helix.plugins.stage.KettleStartup}), called by
 * reflection with plain strings, so Kettle has no build dependency on it: the PDI build puts its jar in {@code lib/}.
 * It keeps the previous copy of each plugin, finishes an apply a crash cut off, and holds a lock so two processes
 * starting at once never apply the same change twice. Nothing here stops Kettle from starting.
 */
public final class StagedPluginChanges {

  static final String ENTRY_CLASS = "org.pentaho.helix.plugins.stage.KettleStartup";
  static final String ROOT = ".plugin-manager";

  private StagedPluginChanges() {
  }

  /** Applies staged changes in every plugin base folder ({@code KETTLE_PLUGIN_BASE_FOLDERS} or the default list). */
  public static void apply( LogChannelInterface log ) {
    apply( baseFolders(), Const.getKettleDirectory(), ENTRY_CLASS, log );
  }

  /** The plugin base folders, as {@link PluginFolder#populateFolders} reads them. */
  static List<String> baseFolders() {
    String paths = EnvUtil.getSystemProperty( Const.PLUGIN_BASE_FOLDERS_PROP );
    if ( paths == null ) {
      paths = Const.DEFAULT_PLUGIN_BASE_FOLDERS;
    }
    List<String> out = new ArrayList<>();
    for ( String folder : paths.split( "," ) ) {
      if ( !Utils.isEmpty( folder.trim() ) ) {
        out.add( folder.trim() );
      }
    }
    return out;
  }

  static void apply( List<String> folders, String dotKettle, String entryClass, LogChannelInterface log ) {
    Set<Path> staged = new LinkedHashSet<>();
    for ( String folder : folders ) {
      Path p = localFolder( folder );
      if ( p != null && Files.isDirectory( p.resolve( ROOT ) ) ) {
        staged.add( p );
      }
    }
    if ( staged.isEmpty() ) {
      return;
    }
    Method applyPdi;
    try {
      applyPdi = Class.forName( entryClass, true, StagedPluginChanges.class.getClassLoader() )
        .getMethod( "applyPdi", String.class, String.class );
    } catch ( ClassNotFoundException | NoSuchMethodException | LinkageError e ) {
      log.logError( "Plugin Manager: " + staged + " may hold staged plugin changes, but helix-plugin-core is not in "
        + "lib/, so they were not applied" );
      return;
    }
    for ( Path p : staged ) {
      try {
        String[] lines = (String[]) applyPdi.invoke( null, p.toString(), dotKettle );
        for ( String line : lines == null ? new String[ 0 ] : lines ) {
          if ( line.startsWith( "ERROR " ) ) {
            log.logError( line.substring( 6 ) );
          } else {
            log.logBasic( line.startsWith( "INFO " ) ? line.substring( 5 ) : line );
          }
        }
      } catch ( InvocationTargetException e ) {
        log.logError( "Plugin Manager: staged plugin changes in " + p + " were not applied", e.getCause() );
      } catch ( Exception | LinkageError e ) {
        log.logError( "Plugin Manager: staged plugin changes in " + p + " were not applied", e );
      }
    }
  }

  /** The folder on disk, or null for a folder that isn't a local path. Two names of one folder count once. */
  private static Path localFolder( String folder ) {
    String f = folder;
    if ( f.startsWith( "file://" ) ) {
      f = f.substring( "file://".length() );
    } else if ( f.contains( "://" ) ) {
      return null;
    }
    try {
      Path p = Paths.get( f ).toAbsolutePath().normalize();
      return Files.isDirectory( p ) ? p.toRealPath() : p;
    } catch ( InvalidPathException | java.io.IOException | SecurityException e ) {
      return null;
    }
  }
}
