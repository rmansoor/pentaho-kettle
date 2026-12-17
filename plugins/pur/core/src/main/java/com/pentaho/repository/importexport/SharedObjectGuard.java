/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2029-07-20
 ******************************************************************************/

package com.pentaho.repository.importexport;

import java.util.ArrayList;
import java.util.List;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.pentaho.di.base.AbstractMeta;
import org.pentaho.di.cluster.ClusterSchemaManagementInterface;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.cluster.SlaveServerManagementInterface;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.partition.PartitionSchemaManagementInterface;
import org.pentaho.di.repository.RepositoryElementInterface;
import org.pentaho.di.shared.DatabaseManagementInterface;
import org.pentaho.di.shared.SharedObjectInterface;
import org.pentaho.di.shared.SharedObjectUtil;
import org.pentaho.di.shared.SharedObjectsManagementInterface;
import org.pentaho.platform.api.engine.IAuthorizationPolicy;
import org.pentaho.platform.engine.core.system.PentahoSystem;
import org.pentaho.platform.security.policy.rolebased.actions.AdministerSecurityAction;
import org.pentaho.platform.security.policy.rolebased.actions.RepositoryCreateAction;

/**
 * Applies access rules to the shared objects (database connections, slave servers, cluster and partition schemas) that
 * a transformation or job carries, when the file crosses the repository boundary through the stream converters.
 * <p>
 * A file refers to a shared object by name. Writing a file never changes a stored shared object; it may only add one
 * the caller is allowed to create. Reading a file hands out a stored secret only to a caller who may administer
 * security; everyone else gets a connection or slave server rebuilt from an allow-list of non-secret fields, enough to
 * link to the stored object by name. This replaces the unconditional {@link SharedObjectUtil#moveAllSharedObjects} on
 * the way in and the unconditional {@link SharedObjectUtil#copySharedObjects} on the way out.
 *
 * @see StreamToTransNodeConverter
 * @see StreamToJobNodeConverter
 */
public final class SharedObjectGuard {
  private static final Log logger = LogFactory.getLog( SharedObjectGuard.class );

  /** Permission to manage data source definitions, owned by the data-access plugin. */
  static final String ACTION_MANAGE_DATASOURCES = "org.pentaho.platform.dataaccess.datasource.security.manage";

  private SharedObjectGuard() {
  }

  static boolean isAllowed( String action ) {
    IAuthorizationPolicy policy = PentahoSystem.get( IAuthorizationPolicy.class );
    return policy != null && policy.isAllowed( action );
  }

  /** Whether the caller may administer security. False when the policy can't be read, so the rule fails closed. */
  static boolean canAdministerSecurity() {
    return isAllowed( AdministerSecurityAction.NAME );
  }

  /** Whether the caller may manage data sources: the data source permission and the create-content permission. */
  static boolean canManageDataSources() {
    return isAllowed( ACTION_MANAGE_DATASOURCES ) && isAllowed( RepositoryCreateAction.NAME );
  }

  // --------------------------------------------------------------------------------------------------- writing a file

  /**
   * Writes the file's shared objects to the target bowl under the access rules, in place of
   * {@link SharedObjectUtil#moveAllSharedObjects}. An object that already exists is never changed, whoever the caller
   * is and whether or not this is an import: a file moved between servers must not repoint a stored connection, which
   * is managed in Data Sources. A new database connection is added only by a caller who may manage data sources; a new
   * slave server, cluster schema or partition schema only by one who may administer security. An object the caller may
   * not add is left out of the bowl, so the file keeps only a reference to it by name. The file's own managers are
   * cleared in every case, as the replaced call did, so the saved file node holds nothing private.
   */
  public static void applyInboundSharedObjects( AbstractMeta meta, Bowl targetBowl ) throws KettleException {
    boolean mayAddConnection = canManageDataSources();
    boolean mayAddOther = canAdministerSecurity();

    move( meta.getSharedObjectManager( DatabaseManagementInterface.class ),
      targetBowl.getManager( DatabaseManagementInterface.class ), mayAddConnection, "database connection" );
    move( meta.getSharedObjectManager( SlaveServerManagementInterface.class ),
      targetBowl.getManager( SlaveServerManagementInterface.class ), mayAddOther, "slave server" );
    move( meta.getSharedObjectManager( ClusterSchemaManagementInterface.class ),
      targetBowl.getManager( ClusterSchemaManagementInterface.class ), mayAddOther, "cluster schema" );
    move( meta.getSharedObjectManager( PartitionSchemaManagementInterface.class ),
      targetBowl.getManager( PartitionSchemaManagementInterface.class ), mayAddOther, "partition schema" );
  }

  private static <T extends SharedObjectInterface<T> & RepositoryElementInterface> void move(
      SharedObjectsManagementInterface<T> source, SharedObjectsManagementInterface<T> target,
      boolean mayAddNew, String type ) throws KettleException {
    if ( source == null ) {
      return;
    }
    try {
      if ( target == null ) {
        return;
      }
      List<String> dropped = new ArrayList<>();
      for ( T object : new ArrayList<>( source.getAll() ) ) {
        String name = object.getName();
        if ( target.get( name ) != null ) {
          continue; // never change a stored shared object; the file keeps the reference by name
        }
        if ( mayAddNew ) {
          object.setObjectId( null );
          target.add( object );
        } else {
          dropped.add( name );
        }
      }
      if ( !dropped.isEmpty() ) {
        logger.warn( "The file refers to " + type + "(s) the caller may not create: " + dropped
          + ". They were not added; the file keeps the reference by name, so it works once an administrator defines "
          + "them." );
      }
    } finally {
      source.clear();
    }
  }

  // --------------------------------------------------------------------------------------------------- reading a file

  /**
   * Copies the bowl's shared objects into the file being exported (as {@link SharedObjectUtil#copySharedObjects}
   * does), then, unless the caller may administer security, replaces each database connection and slave server with a
   * copy built from an allow-list of non-secret fields. Passwords, connection attributes, extra options, a custom URL
   * and a slave server's SSL and proxy settings are left out, so a download never carries a secret. The file still
   * refers to the stored object by name, which is enough to run or edit it on the server. The bowl's live objects are
   * not touched.
   */
  public static void copyForExport( Bowl sourceBowl, AbstractMeta meta, boolean onlyUsedDbs ) throws KettleException {
    SharedObjectUtil.copySharedObjects( sourceBowl, meta, onlyUsedDbs );
    if ( canAdministerSecurity() ) {
      return;
    }
    reduce( meta.getSharedObjectManager( DatabaseManagementInterface.class ) );
    reduce( meta.getSharedObjectManager( SlaveServerManagementInterface.class ) );
  }

  @SuppressWarnings( "unchecked" )
  private static <T extends SharedObjectInterface<T> & RepositoryElementInterface> void reduce(
      SharedObjectsManagementInterface<T> manager ) throws KettleException {
    if ( manager == null ) {
      return;
    }
    for ( T object : new ArrayList<>( manager.getAll() ) ) {
      T safe = null;
      if ( object instanceof DatabaseMeta ) {
        safe = (T) withoutSecrets( (DatabaseMeta) object );
      } else if ( object instanceof SlaveServer ) {
        safe = (T) withoutSecrets( (SlaveServer) object );
      }
      if ( safe != null ) {
        manager.remove( object.getName() );
        manager.add( safe );
      }
    }
  }

  /** A connection with only its name, type, access, host, port, database name and user name. No secrets. */
  private static DatabaseMeta withoutSecrets( DatabaseMeta original ) {
    DatabaseMeta safe = new DatabaseMeta();
    safe.setObjectId( original.getObjectId() );
    safe.setName( original.getName() );
    safe.setDatabaseType( original.getPluginId() );
    safe.setAccessType( original.getAccessType() );
    safe.setHostname( original.getHostname() );
    safe.setDBPort( original.getDatabasePortNumberString() );
    safe.setDBName( databaseNameWithoutOptions( original.getDatabaseName() ) );
    safe.setUsername( original.getUsername() );
    return safe;
  }

  /**
   * The database name up to the first {@code ;} or {@code ?}. A name can carry connection options after one of these
   * (for example {@code shop;password=...} or {@code shop?sslmode=require}), which can hold a secret, so for a caller
   * without Administer Security only the bare name is exported.
   */
  static String databaseNameWithoutOptions( String databaseName ) {
    if ( databaseName == null ) {
      return null;
    }
    int cut = databaseName.length();
    int semicolon = databaseName.indexOf( ';' );
    int question = databaseName.indexOf( '?' );
    if ( semicolon >= 0 ) {
      cut = semicolon;
    }
    if ( question >= 0 && question < cut ) {
      cut = question;
    }
    return databaseName.substring( 0, cut );
  }

  /** A slave server with only its name, host, port, web application name, user name, master flag and SSL on/off. */
  private static SlaveServer withoutSecrets( SlaveServer original ) {
    SlaveServer safe = new SlaveServer();
    safe.setObjectId( original.getObjectId() );
    safe.setName( original.getName() );
    safe.setHostname( original.getHostname() );
    safe.setPort( original.getPort() );
    safe.setWebAppName( original.getWebAppName() );
    safe.setUsername( original.getUsername() );
    safe.setMaster( original.isMaster() );
    safe.setSslMode( original.isSslMode() );
    return safe;
  }
}
