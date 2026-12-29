/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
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

package org.pentaho.di.plugins.tray;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.jar.JarInputStream;
import java.util.jar.Manifest;
import org.pentaho.di.core.plugins.JobEntryPluginType;
import org.pentaho.di.core.plugins.PluginFolder;
import org.pentaho.di.core.plugins.PluginFolderInterface;
import org.pentaho.di.core.plugins.PluginInterface;
import org.pentaho.di.core.plugins.PluginRegistry;
import org.pentaho.di.core.plugins.PluginTypeInterface;
import org.pentaho.di.core.plugins.StepPluginType;

/**
 * The plugins this worker has installed, for its Tray registration (CWDI-364): one entry per folder under each Kettle
 * plugin base folder that holds loaded step or job entry plugins, or that the Plugin Manager installed. A Plugin Manager
 * install takes its id and version from {@code <base>/.plugin-manager/state.json} (the same as plugins.yaml); any other
 * folder is named by itself, with its jar's Implementation-Version when it has one.
 *
 * <p>state.json is read as untrusted input: when it is too big or can't be read, the worker reports no plugins at all
 * ({@code null}: "not reported" in Tray) and logs why. Registration never fails over it. Kettle loads plugins only at
 * start, so the list is built once, at registration.
 */
final class InstalledPlugins {

  static final String SOURCE_PLUGIN_MANAGER = "plugin-manager";
  static final String SOURCE_FOLDER = "folder";
  /** Tray's limits (kettle-tray CWDI-364): longer lists are cut, longer ids left out. */
  static final int MAX_PLUGINS = 256;
  static final int MAX_IDS = 128;
  static final int MAX_LENGTH = 128;
  static final int MAX_FOLDER_LENGTH = 255;
  /** state.json files over this are not read. */
  static final long MAX_STATE_BYTES = 1024 * 1024;

  private static final ObjectMapper JSON = new ObjectMapper();

  private InstalledPlugins() {
  }

  /** From Kettle's plugin base folders and the step and job entry plugins it loaded; null when unreadable. */
  static List<Map<String, Object>> report( Consumer<String> warn ) {
    try {
      List<Path> bases = new ArrayList<>();
      for ( PluginFolderInterface f : PluginFolder.populateFolders( null ) ) {
        bases.add( Paths.get( f.getFolder() ) );
      }
      PluginRegistry registry = PluginRegistry.getInstance();
      // CWDI-417: plugins of every other kind too (database types, VFS, Carte servlets, the Tray plugin itself ...)
      List<PluginInterface> others = new ArrayList<>();
      for ( Class<? extends PluginTypeInterface> type : registry.getPluginTypes() ) {
        if ( type != StepPluginType.class && type != JobEntryPluginType.class ) {
          others.addAll( registry.getPlugins( type ) );
        }
      }
      return report( bases, registry.getPlugins( StepPluginType.class ), registry.getPlugins( JobEntryPluginType.class ),
        others, warn );
    } catch ( RuntimeException | LinkageError e ) {
      warn.accept( "Tray: installed plugins not reported: " + e );
      return null;
    }
  }

  static List<Map<String, Object>> report( List<Path> baseFolders, Collection<PluginInterface> steps,
                                           Collection<PluginInterface> jobEntries, Consumer<String> warn ) {
    return report( baseFolders, steps, jobEntries, List.of(), warn );
  }

  /**
   * As above; {@code others} are the plugins of every other type. Their folders are reported too, without ids: only
   * steps and job entries carry ids, for placement (CWDI-365).
   */
  static List<Map<String, Object>> report( List<Path> baseFolders, Collection<PluginInterface> steps,
                                           Collection<PluginInterface> jobEntries, Collection<PluginInterface> others,
                                           Consumer<String> warn ) {
    // folder key "<base index>/<top folder>" -> entry under construction
    Map<String, Entry> entries = new TreeMap<>();
    List<Path> bases = new ArrayList<>();
    for ( Path b : baseFolders ) {
      bases.add( b.toAbsolutePath().normalize() );
    }
    for ( int i = 0; i < bases.size(); i++ ) {
      Path base = bases.get( i );
      if ( !Files.isDirectory( base ) ) {
        continue;
      }
      Path state = base.resolve( ".plugin-manager" ).resolve( "state.json" );
      if ( Files.exists( state ) ) {
        Map<String, String[]> managed = readState( state, warn );
        if ( managed == null ) {
          return null;
        }
        for ( Map.Entry<String, String[]> m : managed.entrySet() ) {
          String folder = m.getValue()[ 1 ];
          Entry e = entries.computeIfAbsent( i + "/" + folder, k -> new Entry( base, folder ) );
          e.id = m.getKey();
          e.version = m.getValue()[ 0 ];
          e.source = SOURCE_PLUGIN_MANAGER;
        }
      }
    }
    add( entries, bases, steps, true );
    add( entries, bases, jobEntries, false );
    addFolders( entries, bases, others );

    List<Map<String, Object>> out = new ArrayList<>();
    for ( Entry e : entries.values() ) {
      if ( e.source == null ) {
        e.id = e.folder;
        e.version = jarVersion( e.base.resolve( e.folder ) );
        e.source = SOURCE_FOLDER;
      }
      if ( e.id == null || e.id.isEmpty() || e.id.length() > MAX_LENGTH ) {
        continue;
      }
      if ( out.size() == MAX_PLUGINS ) {
        warn.accept( "Tray: more than " + MAX_PLUGINS + " plugins installed; only the first " + MAX_PLUGINS
          + " are reported" );
        break;
      }
      out.add( e.toMap() );
    }
    return out;
  }

  /** id -> {version, folder} from state.json, or null (with a warning) when it can't be used. */
  private static Map<String, String[]> readState( Path state, Consumer<String> warn ) {
    try {
      long size = Files.size( state );
      if ( size > MAX_STATE_BYTES ) {
        warn.accept( "Tray: installed plugins not reported: " + state + " is " + size + " bytes, over "
          + MAX_STATE_BYTES );
        return null;
      }
      JsonNode root = JSON.readTree( Files.readAllBytes( state ) );
      JsonNode plugins = root == null ? null : root.get( "plugins" );
      if ( root == null || !root.isObject() || plugins != null && !plugins.isObject() ) {
        warn.accept( "Tray: installed plugins not reported: " + state + " is not a Plugin Manager state file" );
        return null;
      }
      Map<String, String[]> out = new TreeMap<>();
      if ( plugins == null ) {
        return out;
      }
      Iterator<Map.Entry<String, JsonNode>> it = plugins.fields();
      while ( it.hasNext() ) {
        Map.Entry<String, JsonNode> p = it.next();
        JsonNode version = p.getValue().get( "version" );
        JsonNode folder = p.getValue().get( "folder" );
        String folderName = folder != null && folder.isTextual() ? Paths.get( folder.asText() ).getFileName() + ""
          : p.getKey();
        out.put( p.getKey(), new String[] { version != null && version.isTextual() ? version.asText() : null,
          folderName } );
      }
      return out;
    } catch ( IOException | RuntimeException e ) {
      warn.accept( "Tray: installed plugins not reported: " + state + " can't be read: " + e.getMessage() );
      return null;
    }
  }

  private static void add( Map<String, Entry> entries, List<Path> bases, Collection<PluginInterface> plugins,
                           boolean step ) {
    if ( plugins == null ) {
      return;
    }
    for ( PluginInterface p : plugins ) {
      Path dir = path( p.getPluginDirectory() );
      if ( dir == null || p.getIds() == null || p.getIds().length == 0 ) {
        continue; // built in: kettle-engine's own steps, covered by the PDI version
      }
      for ( int i = 0; i < bases.size(); i++ ) {
        Path base = bases.get( i );
        if ( dir.startsWith( base ) && !dir.equals( base ) ) {
          String folder = base.relativize( dir ).getName( 0 ).toString();
          Entry e = entries.computeIfAbsent( i + "/" + folder, k -> new Entry( base, folder ) );
          ( step ? e.steps : e.jobEntries ).add( p.getIds()[ 0 ] );
          break;
        }
      }
    }
  }

  /** The folders of plugins of other types; a built-in plugin (no plugin folder) is left out. */
  private static void addFolders( Map<String, Entry> entries, List<Path> bases, Collection<PluginInterface> plugins ) {
    if ( plugins == null ) {
      return;
    }
    for ( PluginInterface p : plugins ) {
      Path dir = path( p.getPluginDirectory() );
      if ( dir == null ) {
        continue;
      }
      for ( int i = 0; i < bases.size(); i++ ) {
        Path base = bases.get( i );
        if ( dir.startsWith( base ) && !dir.equals( base ) ) {
          String folder = base.relativize( dir ).getName( 0 ).toString();
          entries.computeIfAbsent( i + "/" + folder, k -> new Entry( base, folder ) );
          break;
        }
      }
    }
  }

  private static Path path( URL url ) {
    try {
      return url == null || !"file".equals( url.getProtocol() ) ? null
        : Paths.get( url.toURI() ).toAbsolutePath().normalize();
    } catch ( URISyntaxException | RuntimeException e ) {
      return null;
    }
  }

  /** The Implementation-Version of the first jar directly in the folder that has one. */
  static String jarVersion( Path folder ) {
    if ( !Files.isDirectory( folder ) ) {
      return null;
    }
    TreeSet<Path> jars = new TreeSet<>();
    try ( DirectoryStream<Path> ds = Files.newDirectoryStream( folder, "*.jar" ) ) {
      ds.forEach( jars::add );
    } catch ( IOException | RuntimeException e ) {
      return null;
    }
    for ( Path jar : jars ) {
      try ( InputStream in = Files.newInputStream( jar ); JarInputStream j = new JarInputStream( in ) ) {
        Manifest mf = j.getManifest();
        String v = mf == null ? null : mf.getMainAttributes().getValue( "Implementation-Version" );
        if ( v != null && !v.isBlank() ) {
          return v.length() > MAX_LENGTH ? null : v;
        }
      } catch ( IOException | RuntimeException e ) {
        // not a jar we can read: try the next
      }
    }
    return null;
  }

  private static final class Entry {
    final Path base;
    final String folder;
    String id;
    String version;
    String source;
    final TreeSet<String> steps = new TreeSet<>();
    final TreeSet<String> jobEntries = new TreeSet<>();

    Entry( Path base, String folder ) {
      this.base = base;
      this.folder = folder;
    }

    Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put( "id", id );
      if ( version != null && version.length() <= MAX_LENGTH ) {
        m.put( "version", version );
      }
      m.put( "source", source );
      String f = base.getFileName() + "/" + folder;
      if ( f.length() <= MAX_FOLDER_LENGTH ) {
        m.put( "folder", f );
      }
      m.put( "steps", ids( steps ) );
      m.put( "jobEntries", ids( jobEntries ) );
      return m;
    }

    private static List<String> ids( TreeSet<String> all ) {
      List<String> out = new ArrayList<>();
      for ( String id : all ) {
        if ( out.size() == MAX_IDS ) {
          break;
        }
        if ( id != null && !id.isEmpty() && id.length() <= MAX_LENGTH ) {
          out.add( id );
        }
      }
      return out;
    }
  }
}
