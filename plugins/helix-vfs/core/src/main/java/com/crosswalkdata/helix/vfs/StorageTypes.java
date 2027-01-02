/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.vfs;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.VfsProviders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The storage providers this plugin offers, found in the plugin's own class loader (PDI keeps each plugin in a loader of
 * its own, so the JDK's default lookup would not see them). Only the cloud stores and network shares are offered: the
 * library's local folder provider would give a connection the machine's disk.
 *
 * <p>SMB (Windows and Samba shares, CWBA-1046) signs in with NTLM, which needs Bouncy Castle 1.79 or later from PDI's
 * own lib/; without it SMB isn't offered and the log says why.</p>
 */
public final class StorageTypes {

  /** The types offered, in the order the connection dialog lists them. */
  public static final List<String> OFFERED = List.of( "s3", "azure", "gcs", "smb" );

  /** SMB's type, offered only with a Bouncy Castle it can use. */
  static final String SMB = "smb";

  private static final Logger LOG = LoggerFactory.getLogger( StorageTypes.class );
  private static final Map<String, VfsProvider> PROVIDERS = new ConcurrentHashMap<>();

  private StorageTypes() {
  }

  /** Loads the offered providers from {@code loader}; called once when PDI starts. */
  static synchronized void load( ClassLoader loader ) {
    load( loader, BouncyCastle.problem( loader ) );
  }

  /** As {@link #load(ClassLoader)}, with why SMB can't run here (null when it can). */
  static synchronized void load( ClassLoader loader, String smbProblem ) {
    for ( VfsProvider p : VfsProviders.load( loader ) ) {
      if ( SMB.equals( p.type() ) && smbProblem != null ) {
        LOG.warn( "Cloud storage (VFS) doesn't offer SMB (Windows and Samba shares): {}", smbProblem );
      } else if ( OFFERED.contains( p.type() ) ) {
        PROVIDERS.put( p.type(), p );
      }
    }
  }

  /** For tests: offer exactly these providers. */
  static synchronized void use( VfsProvider... providers ) {
    PROVIDERS.clear();
    for ( VfsProvider p : providers ) {
      PROVIDERS.put( p.type(), p );
    }
  }

  public static Optional<VfsProvider> of( String type ) {
    return Optional.ofNullable( type == null ? null : PROVIDERS.get( type ) );
  }

  /** The providers offered, in {@link #OFFERED} order (then any others a test gave). */
  public static List<VfsProvider> all() {
    List<VfsProvider> out = new ArrayList<>();
    for ( String t : OFFERED ) {
      of( t ).ifPresent( out::add );
    }
    Set<String> types = PROVIDERS.keySet();
    for ( String t : types ) {
      if ( !OFFERED.contains( t ) ) {
        out.add( PROVIDERS.get( t ) );
      }
    }
    return out;
  }
}
