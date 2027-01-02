/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import org.pentaho.di.connections.ConnectionDetails;
import org.pentaho.di.connections.annotations.Encrypted;
import org.pentaho.di.core.bowl.Bowl;
import org.pentaho.di.core.encryption.Encr;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.metastore.persist.MetaStoreAttribute;
import org.pentaho.metastore.persist.MetaStoreElementType;
import org.pentaho.support.encryption.KettleTwoWayPasswordEncoder;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A cloud storage connection of PDI (CWBA-395): a storage type of the shared library (s3, azure, gcs, smb), the bucket,
 * container or share, an optional prefix, an authentication method, the provider's settings, and its secrets.
 * <p>
 * Kept in PDI's metastore like every other connection. Each secret is a field of its own, {@link Encrypted}. A secret
 * that uses a variable is saved as written and resolved when the connection is used; a secret typed in is saved only
 * with PDI's AES password encoder ({@link SecretStorage}). Secrets never go into a transformation or job file, which
 * names the connection only ({@code vfsc://<name>/<path>}). {@link #toString()} shows no secret.
 */
@MetaStoreElementType( name = "Cloud storage (VFS) connection",
  description = "A cloud storage connection (Amazon S3, Azure Blob Storage, Google Cloud Storage, Windows and Samba shares) used as vfsc://" )
public class CloudStorageDetails implements ConnectionDetails {

  public static final String TYPE = "vfsc";

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() { };

  @MetaStoreAttribute private String name;
  @MetaStoreAttribute private String description;
  /** The library's provider type: s3, azure, gcs or smb. */
  @MetaStoreAttribute private String storageType;
  /** The bucket or container; for smb the share, \\server\share. */
  @MetaStoreAttribute private String container;
  /** A folder inside it, or empty for all of it. */
  @MetaStoreAttribute private String prefix;
  @MetaStoreAttribute private String authMethod;
  /** The provider's settings (no secrets), as a JSON object. */
  @MetaStoreAttribute private String settings;
  /** The secret fields of the offered providers (s3: secretKey, sessionToken; azure: sharedKey, sasToken,
   * clientSecret; gcs: serviceAccountKey; smb: password), one metastore attribute each. */
  public static final List<String> SECRET_NAMES = List.of( "secretKey", "sessionToken", "sharedKey", "sasToken", "clientSecret", "serviceAccountKey",
    "password" );

  @MetaStoreAttribute @Encrypted private String secretKey;
  @MetaStoreAttribute @Encrypted private String sessionToken;
  @MetaStoreAttribute @Encrypted private String sharedKey;
  @MetaStoreAttribute @Encrypted private String sasToken;
  @MetaStoreAttribute @Encrypted private String clientSecret;
  @MetaStoreAttribute @Encrypted private String serviceAccountKey;
  /** SMB's (CWBA-1046): the share account's password. */
  @MetaStoreAttribute @Encrypted private String password;
  /** Connections saved by the first versions of the plugin kept every secret in this one JSON value, encoded by PDI.
   * It is read, so that they still work, and never written again: saving moves its secrets into their own fields. Not
   * {@link Encrypted}: this class decodes it ({@link #earlierSecrets()}), because PDI's AES encoder refuses to read
   * a value of PDI's own encoder, and the connection manager reads every connection at once. */
  @MetaStoreAttribute private String secrets;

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

  /** The secrets as the first versions of the plugin kept them (JSON), for {@link #secretsMap()}; never written. */
  public String getSecrets() {
    return secrets;
  }

  public void setSecrets( String secrets ) {
    this.secrets = secrets;
  }

  public String getSecretKey() {
    return secretKey;
  }

  public void setSecretKey( String secretKey ) {
    this.secretKey = secretKey;
  }

  public String getSessionToken() {
    return sessionToken;
  }

  public void setSessionToken( String sessionToken ) {
    this.sessionToken = sessionToken;
  }

  public String getSharedKey() {
    return sharedKey;
  }

  public void setSharedKey( String sharedKey ) {
    this.sharedKey = sharedKey;
  }

  public String getSasToken() {
    return sasToken;
  }

  public void setSasToken( String sasToken ) {
    this.sasToken = sasToken;
  }

  public String getClientSecret() {
    return clientSecret;
  }

  public void setClientSecret( String clientSecret ) {
    this.clientSecret = clientSecret;
  }

  public String getServiceAccountKey() {
    return serviceAccountKey;
  }

  public void setServiceAccountKey( String serviceAccountKey ) {
    this.serviceAccountKey = serviceAccountKey;
  }

  public String getPassword() {
    return password;
  }

  public void setPassword( String password ) {
    this.password = password;
  }

  /** Whether the connection still has secrets as the first versions of the plugin kept them: save it again. */
  public boolean hasEarlierSecrets() {
    return secrets != null && !secrets.isBlank();
  }

  public Map<String, String> settingsMap() {
    return read( settings );
  }

  public void settingsMap( Map<String, String> values ) {
    settings = write( values );
  }

  /** The secrets as written (references unresolved): the own fields, and any the connection kept the earlier way. */
  public Map<String, String> secretsMap() {
    Map<String, String> out = new LinkedHashMap<>( earlierSecrets() );
    put( out, "secretKey", secretKey );
    put( out, "sessionToken", sessionToken );
    put( out, "sharedKey", sharedKey );
    put( out, "sasToken", sasToken );
    put( out, "clientSecret", clientSecret );
    put( out, "serviceAccountKey", serviceAccountKey );
    put( out, "password", password );
    return Collections.unmodifiableMap( out );
  }

  /** Sets every secret field (an empty or missing value clears it) and drops the earlier JSON form. */
  public void secretsMap( Map<String, String> values ) {
    if ( values != null ) {
      for ( String k : values.keySet() ) {
        if ( !SECRET_NAMES.contains( k ) ) {
          throw new IllegalArgumentException( "'" + k + "' is not a secret this connection can keep." );
        }
      }
    }
    secretKey = blankToNull( values == null ? null : values.get( "secretKey" ) );
    sessionToken = blankToNull( values == null ? null : values.get( "sessionToken" ) );
    sharedKey = blankToNull( values == null ? null : values.get( "sharedKey" ) );
    sasToken = blankToNull( values == null ? null : values.get( "sasToken" ) );
    clientSecret = blankToNull( values == null ? null : values.get( "clientSecret" ) );
    serviceAccountKey = blankToNull( values == null ? null : values.get( "serviceAccountKey" ) );
    password = blankToNull( values == null ? null : values.get( "password" ) );
    secrets = null;
  }

  /** The secrets kept the earlier way, decoded: PDI's own encoding with its own decoder, whichever encoder is on now;
   * an AES-encoded value with the configured (AES) encoder. */
  private Map<String, String> earlierSecrets() {
    if ( !hasEarlierSecrets() ) {
      return Collections.emptyMap();
    }
    String json = secrets;
    if ( json.startsWith( Encr.PASSWORD_ENCRYPTED_PREFIX ) ) {
      json = new KettleTwoWayPasswordEncoder().decode( json, true );
    } else if ( json.startsWith( SecretStorage.AES_PREFIX ) ) {
      json = Encr.decryptPasswordOptionallyEncrypted( json );
    }
    return read( json );
  }

  private static void put( Map<String, String> out, String name, String value ) {
    if ( value != null && !value.isEmpty() ) {
      out.put( name, value );
    }
  }

  private static String blankToNull( String v ) {
    return v == null || v.isEmpty() ? null : v;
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
