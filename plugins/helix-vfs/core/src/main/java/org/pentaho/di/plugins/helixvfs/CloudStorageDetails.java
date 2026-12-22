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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import org.pentaho.di.connections.ConnectionDetails;
import org.pentaho.di.connections.annotations.Encrypted;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.metastore.persist.MetaStoreAttribute;
import org.pentaho.metastore.persist.MetaStoreElementType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * A cloud storage connection of PDI (CWBA-395): a storage type of the shared library (s3, azure, gcs), the bucket or
 * container, an optional prefix, an authentication method, the provider's settings, and its secrets.
 * <p>
 * Kept in PDI's metastore like every other connection. The secrets are one field, {@link Encrypted}, so PDI's own
 * password encoding protects them at rest; they never go into a transformation or job file, which names the
 * connection only ({@code vfsc://<name>/<path>}). {@link #toString()} shows no secret.
 */
@MetaStoreElementType( name = "Cloud storage (VFS) connection",
  description = "A cloud storage connection (Amazon S3, Azure Blob Storage, Google Cloud Storage) used as vfsc://" )
public class CloudStorageDetails implements ConnectionDetails {

  public static final String TYPE = "vfsc";

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() { };

  @MetaStoreAttribute private String name;
  @MetaStoreAttribute private String description;
  /** The library's provider type: s3, azure or gcs. */
  @MetaStoreAttribute private String storageType;
  /** The bucket or container. */
  @MetaStoreAttribute private String container;
  /** A folder inside it, or empty for all of it. */
  @MetaStoreAttribute private String prefix;
  @MetaStoreAttribute private String authMethod;
  /** The provider's settings (no secrets), as a JSON object. */
  @MetaStoreAttribute private String settings;
  /** The provider's secrets, as a JSON object, encrypted by PDI. */
  @MetaStoreAttribute @Encrypted private String secrets;

  private transient VariableSpace space;
  private transient CloudStorageComposite composite;

  @Override public String getName() {
    return name;
  }

  @Override public void setName( String name ) {
    this.name = name;
  }

  @Override public String getType() {
    return TYPE;
  }

  @Override public String getDescription() {
    return description;
  }

  @Override public void setDescription( String description ) {
    this.description = description;
  }

  public String getStorageType() {
    return storageType;
  }

  public void setStorageType( String storageType ) {
    this.storageType = storageType;
  }

  public String getContainer() {
    return container;
  }

  public void setContainer( String container ) {
    this.container = container;
  }

  public String getPrefix() {
    return prefix;
  }

  public void setPrefix( String prefix ) {
    this.prefix = prefix;
  }

  public String getAuthMethod() {
    return authMethod;
  }

  public void setAuthMethod( String authMethod ) {
    this.authMethod = authMethod;
  }

  /** The metastore's form of the settings; use {@link #settingsMap()}. */
  public String getSettings() {
    return settings;
  }

  public void setSettings( String settings ) {
    this.settings = settings;
  }

  /** The metastore's form of the secrets; use {@link #secretsMap()}. */
  public String getSecrets() {
    return secrets;
  }

  public void setSecrets( String secrets ) {
    this.secrets = secrets;
  }

  public Map<String, String> settingsMap() {
    return read( settings );
  }

  public void settingsMap( Map<String, String> values ) {
    settings = write( values );
  }

  public Map<String, String> secretsMap() {
    return read( secrets );
  }

  public void secretsMap( Map<String, String> values ) {
    secrets = write( values );
  }

  /** The library's connection, without secrets. */
  public VfsConnection toVfsConnection() throws VfsException.InvalidPath {
    String p = prefix == null ? "" : prefix.trim();
    while ( p.startsWith( "/" ) ) {
      p = p.substring( 1 );
    }
    while ( p.endsWith( "/" ) ) {
      p = p.substring( 0, p.length() - 1 );
    }
    VfsPath root = p.isEmpty() ? VfsPath.ROOT : VfsPath.of( p );
    String method = authMethod == null || authMethod.isBlank() ? null : authMethod;
    return new VfsConnection( storageType, name, container == null ? "" : container.trim(), root, method, settingsMap() );
  }

  private static Map<String, String> read( String json ) {
    if ( json == null || json.isBlank() ) {
      return Collections.emptyMap();
    }
    try {
      return Collections.unmodifiableMap( new LinkedHashMap<>( JSON.readValue( json, MAP ) ) );
    } catch ( JsonProcessingException e ) {
      // never repeat the text: it may hold a secret
      throw new IllegalStateException( "The connection's stored values can't be read." );
    }
  }

  private static String write( Map<String, String> values ) {
    Map<String, String> clean = new TreeMap<>();
    if ( values != null ) {
      values.forEach( ( k, v ) -> {
        if ( k != null && v != null && !v.isEmpty() ) {
          clean.put( k, v );
        }
      } );
    }
    try {
      return JSON.writeValueAsString( clean );
    } catch ( JsonProcessingException e ) {
      throw new IllegalStateException( "The connection's values can't be stored." );
    }
  }

  @Override public VariableSpace getSpace() {
    return space;
  }

  @Override public void setSpace( VariableSpace space ) {
    this.space = space;
  }

  @Override public Object openDialog( Bowl bowl, Object wCompositeWrapper, Object props ) {
    composite = CloudStorageComposite.openIn( this, wCompositeWrapper, props );
    return composite;
  }

  @Override public void closeDialog() {
    if ( composite != null ) {
      composite.close();
      composite = null;
    }
  }

  @Override public String toString() {
    return "CloudStorageDetails[name=" + name + ", storageType=" + storageType + ", container=" + container
      + ", prefix=" + prefix + ", authMethod=" + authMethod + ", settings=" + settingsMap().keySet()
      + ", secrets=" + secretsMap().keySet() + "]";
  }
}
