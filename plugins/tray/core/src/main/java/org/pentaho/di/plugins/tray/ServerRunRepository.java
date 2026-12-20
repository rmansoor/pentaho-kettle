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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleVariablesList;
import org.pentaho.di.core.bowl.BaseBowl;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.util.EnvUtil;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.variables.Variables;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.repository.ObjectId;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.repository.RepositoryDirectory;
import org.pentaho.di.repository.RepositoryDirectoryInterface;
import org.pentaho.di.repository.StringObjectId;
import org.pentaho.di.shared.MemorySharedObjectsIO;
import org.pentaho.di.shared.SharedObjectsIO;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.metastore.api.IMetaStore;
import org.pentaho.metastore.stores.memory.MemoryMetaStore;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * The repository a server run sees: the pipelines of its package and nothing else. It can't be written to. Connections
 * come only from the package, shared objects of this worker stay out, and the worker's own settings are blanked.
 */
final class ServerRunRepository implements InvocationHandler {

  static final String TEMP_DIR = "java.io.tmpdir";
  private static final Set<String> VISIBLE = Set.of( "file.separator", "path.separator", "line.separator", "file.encoding",
    "java.version", "java.runtime.version", "java.vendor", "os.name", "os.version", "os.arch", "user.timezone",
    "user.language", "user.country" );
  private static final String TRANS = "transformation";
  private static final String JOB = "job";

  private final ServerRunPackage run;
  private final Path temp;
  private final Set<String> hidden;
  private final IMetaStore metaStore = new MemoryMetaStore();
  private final Bowl bowl = new RunBowl();
  private final RepositoryDirectory root = new Folder();
  private final LogChannel log = new LogChannel( "Pentaho Server run" );
  private Repository self;

  private ServerRunRepository( ServerRunPackage run, Path temp ) {
    this.run = run;
    this.temp = temp;
    this.hidden = workerSettings();
    root.setObjectId( new StringObjectId( "/" ) );
    for ( String path : run.pipelines().keySet() ) {
      addDirectory( path.substring( 0, Math.max( 0, path.lastIndexOf( '/' ) ) ) );
    }
  }

  static Repository of( ServerRunPackage run, Path temp ) {
    ServerRunRepository handler = new ServerRunRepository( run, temp );
    handler.self = (Repository) Proxy.newProxyInstance( ServerRunRepository.class.getClassLoader(),
      new Class<?>[] { Repository.class }, handler );
    return handler.self;
  }

  /** The empty metastore of a server run, or null when the repository is another one. */
  static IMetaStore metaStoreOf( Repository repository ) {
    return repository != null && Proxy.isProxyClass( repository.getClass() )
      && Proxy.getInvocationHandler( repository ) instanceof ServerRunRepository mine ? mine.metaStore : null;
  }

  /** Whether a pipeline belongs to a server run but was loaded from somewhere else than its package. */
  static boolean isForeign( Repository repository, ObjectId id ) {
    return repository != null && Proxy.isProxyClass( repository.getClass() )
      && Proxy.getInvocationHandler( repository ) instanceof ServerRunRepository mine
      && ( id == null || !mine.run.pipelines().containsKey( id.getId() ) );
  }

  /** The run's main pipeline: a TransMeta or a JobMeta. */
  static Object main( Repository repository ) throws KettleException {
    ServerRunRepository mine = (ServerRunRepository) Proxy.getInvocationHandler( repository );
    return mine.load( mine.run.main(), "job".equals( mine.run.kind() ) ? JOB : TRANS, null );
  }

  @Override
  public Object invoke( Object proxy, Method method, Object[] args ) throws Throwable {
    switch ( method.getName() ) {
      case "equals":
        return proxy == args[ 0 ];
      case "hashCode":
        return System.identityHashCode( proxy );
      case "toString":
      case "getName":
        return "Pentaho Server run";
      case "getBowl":
        return bowl;
      case "getLog":
        return log;
      case "getMetaStore":
      case "getRepositoryMetaStore":
        return metaStore;
      case "isConnected":
        return true;
      case "connect":
      case "disconnect":
      case "clearSharedObjectCache":
        return null;
      case "getRepositoryMeta":
      case "getUserInfo":
      case "getSecurityProvider":
      case "getSecurityManager":
      case "getUnderlyingRepository":
      case "readTransSharedObjects":
      case "readJobMetaSharedObjects":
        return null; // there are none
      case "loadRepositoryDirectoryTree":
        return root;
      case "findDirectory":
        return args[ 0 ] == null ? null : root.findDirectory( args[ 0 ] instanceof ObjectId id ? id.getId() : (String) args[ 0 ] );
      case "getTransformationID":
        return id( (String) args[ 0 ], (RepositoryDirectoryInterface) args[ 1 ], ".ktr" );
      case "getJobId":
        return id( (String) args[ 0 ], (RepositoryDirectoryInterface) args[ 1 ], ".kjb" );
      case "loadTransformation":
        return load( path( args, ".ktr" ), TRANS, parent( args ) );
      case "loadJob":
        return load( path( args, ".kjb" ), JOB, parent( args ) );
      default:
        String why = "A run of the Pentaho Server has only its own pipelines here; it can't use the repository ("
          + method.getName() + ")";
        throw Arrays.stream( method.getExceptionTypes() ).anyMatch( t -> t.isAssignableFrom( KettleException.class ) )
          ? new KettleException( why ) : new UnsupportedOperationException( why );
    }
  }

  /** The arguments are (name, folder, ...), (bowl, name, folder, ...) or (id, ...). */
  private String path( Object[] args, String extension ) throws KettleException {
    if ( args[ 0 ] instanceof ObjectId id ) {
      return id.getId();
    }
    int first = args[ 0 ] instanceof String ? 0 : 1;
    String name = (String) args[ first ];
    ObjectId id = id( name, (RepositoryDirectoryInterface) args[ first + 1 ], extension );
    if ( id == null ) {
      throw new KettleException( "The run's package has no pipeline " + name + " in the folder "
        + ( args[ first + 1 ] == null ? null : ( (RepositoryDirectoryInterface) args[ first + 1 ] ).getPath() ) + ". The Pentaho Server "
        + "sends only pipelines whose names it knew when the run was submitted" );
    }
    return id.getId();
  }

  private static VariableSpace parent( Object[] args ) {
    return args[ args.length - 1 ] instanceof VariableSpace space ? space : null;
  }

  private ObjectId id( String name, RepositoryDirectoryInterface folder, String extension ) {
    if ( name == null || folder == null ) {
      return null;
    }
    String dir = folder.getPath();
    String path = ( dir.endsWith( "/" ) ? dir : dir + "/" ) + name;
    return run.pipelines().containsKey( path ) ? new StringObjectId( path )
      : run.pipelines().containsKey( path + extension ) ? new StringObjectId( path + extension ) : null;
  }

  private Object load( String path, String kind, VariableSpace parent ) throws KettleException {
    String xml = run.pipelines().get( path );
    Document document = xml == null ? null : XMLHandler.loadXMLString( xml );
    Element top = document == null ? null : document.getDocumentElement();
    if ( top == null || !kind.equals( top.getNodeName() ) ) {
      throw new KettleException( "The run's package has no " + kind + " " + path );
    }
    onlyTheRunsConnections( document, top );
    RepositoryDirectoryInterface folder = root.findDirectory( path.substring( 0, Math.max( 1, path.lastIndexOf( '/' ) ) ) );
    // Before loading: when a pipeline's folder changes later, Kettle rewrites ${Internal.Entry.Current.Directory} in it.
    setText( document, kind.equals( TRANS ) ? XMLHandler.getSubNode( top, "info" ) : top, "directory", folder.getPath() );
    VariableSpace space = parent == null ? settings() : parent;
    if ( kind.equals( TRANS ) ) {
      TransMeta meta = new TransMeta();
      meta.setBowl( bowl );
      meta.setRepository( self );
      meta.setRepositoryDirectory( folder );
      meta.loadXML( top, null, metaStore, self, true, space, null );
      meta.setRepositoryDirectory( folder );
      meta.setObjectId( new StringObjectId( path ) );
      meta.setMetaStore( metaStore );
      fill( meta );
      meta.setInternalKettleVariables();
      meta.clearChanged();
      return meta;
    }
    JobMeta meta = new JobMeta();
    meta.setBowl( bowl );
    meta.setRepository( self );
    meta.setRepositoryDirectory( folder );
    meta.loadXML( top, null, self, metaStore, false, null );
    meta.setRepositoryDirectory( folder );
    meta.setObjectId( new StringObjectId( path ) );
    meta.setMetaStore( metaStore );
    meta.copyVariablesFrom( space );
    fill( meta );
    meta.setInternalKettleVariables();
    meta.clearChanged();
    return meta;
  }

  private static void setText( Document document, Node in, String tag, String text ) {
    if ( in == null ) {
      return;
    }
    for ( Node n = in.getFirstChild(); n != null; ) {
      Node next = n.getNextSibling();
      if ( tag.equals( n.getNodeName() ) ) {
        in.removeChild( n );
      }
      n = next;
    }
    in.appendChild( document.createElement( tag ) ).appendChild( document.createTextNode( text ) );
  }

  private void onlyTheRunsConnections( Document document, Element top ) throws KettleException {
    for ( Node n = top.getFirstChild(); n != null; ) {
      Node next = n.getNextSibling();
      if ( DatabaseMeta.XML_TAG.equals( n.getNodeName() ) ) {
        top.removeChild( n );
      }
      n = next;
    }
    if ( run.connections() != null ) {
      Node before = top.getFirstChild();
      for ( String xml : run.connections() ) {
        Document connection = XMLHandler.loadXMLString( xml );
        if ( !DatabaseMeta.XML_TAG.equals( connection.getDocumentElement().getNodeName() ) ) {
          throw new KettleException( "The run's package has a connection that can't be read" );
        }
        top.insertBefore( document.importNode( connection.getDocumentElement(), true ), before );
      }
    }
  }

  private void addDirectory( String path ) {
    RepositoryDirectoryInterface at = root;
    StringBuilder full = new StringBuilder();
    for ( String part : path.split( "/" ) ) {
      if ( part.isEmpty() ) {
        continue;
      }
      full.append( '/' ).append( part );
      RepositoryDirectoryInterface next = at.findChild( part );
      if ( next == null ) {
        next = new Folder( at, part );
        next.setObjectId( new StringObjectId( full.toString() ) );
        ( (RepositoryDirectory) at ).addSubdirectory( (RepositoryDirectory) next );
      }
      at = next;
    }
  }

  /** Kettle uses a folder's text as its path when it works out ${Internal.Entry.Current.Directory}. */
  private static final class Folder extends RepositoryDirectory {
    private static final long serialVersionUID = 1L;

    Folder() {
    }

    Folder( RepositoryDirectoryInterface parent, String name ) {
      super( parent, name );
    }

    @Override
    public String toString() {
      return getPath();
    }
  }

  // ---------------------------------------------------------------- settings

  /** A new variable space as a pipeline of this run may see it. */
  VariableSpace settings() {
    Variables v = new Variables();
    v.initializeVariablesFrom( null );
    fill( v );
    return v;
  }

  /** {@link #settings} for a run that is about to start. */
  static void fill( Repository repository, VariableSpace space ) {
    ( (ServerRunRepository) Proxy.getInvocationHandler( repository ) ).fill( space );
  }

  /**
   * Blanks this worker's settings, then sets the run's. They are blanked and not removed: steps and entries take all
   * system properties again, and then their parent's values over them.
   */
  private void fill( VariableSpace space ) {
    for ( String name : hidden ) {
      space.setVariable( name, "" );
    }
    for ( Map.Entry<String, String> v : run.variablesOrNone().entrySet() ) {
      space.setVariable( v.getKey(), v.getValue() );
    }
    space.setVariable( TEMP_DIR, temp.toString() );
  }

  private static Set<String> workerSettings() {
    Set<String> names = new TreeSet<>( System.getProperties().stringPropertyNames() );
    try {
      EnvUtil.readProperties( Const.KETTLE_PROPERTIES ).keySet().forEach( k -> names.add( String.valueOf( k ) ) );
    } catch ( KettleException e ) {
      // What Kettle read when it started is in the system properties
    }
    Map<String, String> kettles = KettleVariablesList.getInstance().getDescriptionMap();
    names.removeIf( n -> VISIBLE.contains( n ) || n.equals( TEMP_DIR ) || n.startsWith( "Internal." )
      || n.startsWith( "KETTLE_" ) && kettles.containsKey( n ) && !n.contains( "PASSWORD" ) );
    return names;
  }

  /** Nothing of this worker: no shared connections, no stored VFS connections. */
  private final class RunBowl extends BaseBowl {
    private final SharedObjectsIO shared = new MemorySharedObjectsIO();

    @Override
    public IMetaStore getMetastore() {
      return metaStore;
    }

    @Override
    public SharedObjectsIO getSharedObjectsIO() {
      return shared;
    }

    @Override
    public VariableSpace getADefaultVariableSpace() {
      return settings();
    }
  }
}
