// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.notices;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Adds third-party notices to an assembled zip (CWDI-612).
 *
 * <p>For every jar in the zip it works out the coordinates and licence, then writes {@code THIRD-PARTY-NOTICES.txt}
 * and {@code licenses/<artifact>/...} (each jar's own LICENSE, NOTICE and COPYING files) into the zip, under the
 * zip's base directory. It fails when a jar's licence is not on the allow-list ({@link Licences#ALLOWED}).</p>
 *
 * <p>Licence sources, first match wins: the overrides file ({@code groupId:artifactId=licence},
 * {@code groupId:*=licence}, {@code jar:<file name prefix>=licence} or {@code path:<end of the path in the zip>=licence},
 * the last for jars that are renamed on assembly, like the SWT jars), the jar's own pom (or, for a jar without Maven
 * metadata, the pom of the same file in the local Maven repository; for a classifier jar, the pom of its coordinates),
 * its parent poms there, the manifest's Bundle-License, the text of the jar's LICENSE file.</p>
 *
 * <p>Usage: {@code ThirdPartyNotices <zip> [--repo <local maven repo>] [--overrides <file>] [--report-only]}</p>
 */
public final class ThirdPartyNotices {

  static final String NOTICES_FILE = "THIRD-PARTY-NOTICES.txt";
  static final String LICENCES_DIR = "licenses/";

  private static final Pattern LICENCE_FILE =
    Pattern.compile( "(?i)(meta-inf/)?[^/]*(licen[cs]e|notice|copying)[^/]*" );

  /** What we know about one jar. */
  static final class JarInfo {
    final String path;
    String groupId;
    String artifactId;
    String version;
    final Set<String> licenceNames = new LinkedHashSet<>();
    final Set<String> licenceIds = new LinkedHashSet<>();
    /** Licence names in a list that the tool could not map to an identifier, next to names it could. */
    final List<String> unrecognised = new ArrayList<>();
    /** The licence this jar is used under when its list offers several, or null. */
    String elected;
    /** True when a reviewed {@code elect:} override chose it, false when the election rule did. */
    boolean electedByOverride;
    String source = "none";
    byte[] repositoryPom;
    final Map<String, byte[]> licenceFiles = new LinkedHashMap<>();

    JarInfo( String path ) {
      this.path = path;
    }

    String fileName() {
      return path.substring( path.lastIndexOf( '/' ) + 1 );
    }

    String key() {
      return groupId != null && artifactId != null ? groupId + ":" + artifactId : null;
    }

    String coordinates() {
      return key() == null ? "(no Maven metadata)" : key() + ":" + ( version == null ? "?" : version );
    }

    String folder() {
      return key() != null ? groupId + "_" + artifactId + ( version == null ? "" : "_" + version )
        : fileName().replaceAll( "\\.jar$", "" );
    }
  }

  private final PomLicences poms;
  private final Map<String, String> overrides;
  private final Path repository;
  private Map<String, List<Path>> jarIndex;

  ThirdPartyNotices( Path repository, Map<String, String> overrides ) {
    this.poms = new PomLicences( repository );
    this.overrides = overrides;
    this.repository = repository;
  }

  /** Jars of the local repository by file name, built on first use. */
  private List<Path> inRepository( String fileName ) throws IOException {
    if ( repository == null || !Files.isDirectory( repository ) ) {
      return List.of();
    }
    if ( jarIndex == null ) {
      Map<String, List<Path>> index = new HashMap<>();
      try ( Stream<Path> files = Files.walk( repository ) ) {
        files.filter( f -> f.getFileName().toString().endsWith( ".jar" ) )
          .forEach( f -> index.computeIfAbsent( f.getFileName().toString(), k -> new ArrayList<>() ).add( f ) );
      }
      jarIndex = index;
    }
    return jarIndex.getOrDefault( fileName, List.of() );
  }

  public static void main( String[] args ) throws IOException {
    if ( args.length == 0 ) {
      throw new IllegalArgumentException(
        "usage: ThirdPartyNotices <zip> [--repo <dir>] [--overrides <file>] [--report-only]" );
    }
    Path zip = Paths.get( args[ 0 ] ).toAbsolutePath();
    Path repo = null;
    Path overridesFile = null;
    boolean reportOnly = false;
    for ( int i = 1; i < args.length; i++ ) {
      switch ( args[ i ] ) {
        case "--repo":
          repo = Paths.get( args[ ++i ] );
          break;
        case "--overrides":
          overridesFile = Paths.get( args[ ++i ] );
          break;
        case "--report-only":
          reportOnly = true;
          break;
        default:
          throw new IllegalArgumentException( "unknown argument " + args[ i ] );
      }
    }
    ThirdPartyNotices tool = new ThirdPartyNotices( repo, readOverrides( overridesFile ) );
    List<JarInfo> jars = tool.process( zip );
    List<JarInfo> refused = refused( jars );
    System.out.println( "third-party-notices: " + jars.size() + " jars in " + zip.getFileName() + ", "
      + refused.size() + " not allowed" );
    Set<String> unrecognised = new java.util.TreeSet<>();
    for ( JarInfo j : jars ) {
      for ( String name : j.unrecognised ) {
        unrecognised.add( j.coordinates() + " lists \"" + name + "\"" );
      }
    }
    if ( !unrecognised.isEmpty() ) {
      System.out.println( "third-party-notices: licence names in a list that this tool does not recognise ("
        + unrecognised.size() + "; the jars passed on another licence in the list):" );
      unrecognised.forEach( u -> System.out.println( "  " + u ) );
    }
    if ( !refused.isEmpty() ) {
      StringBuilder msg = new StringBuilder( "Licences not on the allow-list (add a reviewed override or remove the jar):" );
      for ( JarInfo j : refused ) {
        msg.append( "\n  " ).append( j.path ).append( "  " ).append( j.coordinates() ).append( "  " )
          .append( j.licenceIds ).append( " from " ).append( j.source ).append( " " ).append( j.licenceNames );
      }
      if ( reportOnly ) {
        System.out.println( msg );
      } else {
        throw new IllegalStateException( msg.toString() );
      }
    }
  }

  static Map<String, String> readOverrides( Path file ) throws IOException {
    Map<String, String> map = new LinkedHashMap<>();
    if ( file == null ) {
      return map;
    }
    for ( String line : Files.readAllLines( file, StandardCharsets.UTF_8 ) ) {
      String l = line.trim();
      if ( l.isEmpty() || l.startsWith( "#" ) ) {
        continue;
      }
      int eq = l.indexOf( '=' );
      if ( eq > 0 ) {
        map.put( l.substring( 0, eq ).trim(), l.substring( eq + 1 ).trim() );
      }
    }
    return map;
  }

  static List<JarInfo> refused( List<JarInfo> jars ) {
    List<JarInfo> out = new ArrayList<>();
    for ( JarInfo j : jars ) {
      if ( !Licences.allowed( j.licenceIds ) ) {
        out.add( j );
      }
    }
    return out;
  }

  /** Scans the zip, then rewrites it with the notices added. Returns the jars found. */
  List<JarInfo> process( Path zip ) throws IOException {
    zip = zip.toAbsolutePath();
    List<JarInfo> jars = new ArrayList<>();
    String base = null;
    boolean sameBase = true;
    try ( ZipInputStream in = new ZipInputStream( Files.newInputStream( zip ) ) ) {
      for ( ZipEntry e; ( e = in.getNextEntry() ) != null; ) {
        String name = e.getName();
        int slash = name.indexOf( '/' );
        String first = slash > 0 ? name.substring( 0, slash + 1 ) : "";
        if ( base == null ) {
          base = first;
        } else if ( !base.equals( first ) ) {
          sameBase = false;
        }
        if ( !e.isDirectory() && name.toLowerCase( Locale.ROOT ).endsWith( ".jar" ) ) {
          jars.add( scanJar( name, in.readAllBytes() ) );
        }
      }
    }
    String prefix = sameBase && base != null ? base : "";
    Path tmp = Files.createTempFile( zip.getParent(), zip.getFileName().toString(), ".tmp" );
    try ( ZipInputStream in = new ZipInputStream( Files.newInputStream( zip ) );
          ZipOutputStream out = new ZipOutputStream( Files.newOutputStream( tmp ) ) ) {
      for ( ZipEntry e; ( e = in.getNextEntry() ) != null; ) {
        String name = e.getName();
        if ( name.equals( prefix + NOTICES_FILE ) || name.startsWith( prefix + LICENCES_DIR ) ) {
          continue; // replaced below; makes a second run idempotent
        }
        ZipEntry copy = new ZipEntry( name );
        copy.setTime( e.getTime() );
        out.putNextEntry( copy );
        in.transferTo( out );
        out.closeEntry();
      }
      add( out, prefix + NOTICES_FILE, notices( jars ).getBytes( StandardCharsets.UTF_8 ) );
      Set<String> written = new LinkedHashSet<>();
      for ( JarInfo j : jars ) {
        for ( Map.Entry<String, byte[]> f : j.licenceFiles.entrySet() ) {
          String target = prefix + LICENCES_DIR + j.folder() + "/" + f.getKey().replace( '/', '_' );
          if ( written.add( target ) ) {
            add( out, target, f.getValue() );
          }
        }
      }
    }
    Files.move( tmp, zip, StandardCopyOption.REPLACE_EXISTING );
    return jars;
  }

  private static void add( ZipOutputStream out, String name, byte[] data ) throws IOException {
    out.putNextEntry( new ZipEntry( name ) );
    out.write( data );
    out.closeEntry();
  }

  JarInfo scanJar( String path, byte[] bytes ) throws IOException {
    JarInfo info = new JarInfo( path );
    byte[] pom = null;
    String bundleLicence = null;
    try ( ZipInputStream jar = new ZipInputStream( new ByteArrayInputStream( bytes ) ) ) {
      for ( ZipEntry e; ( e = jar.getNextEntry() ) != null; ) {
        String name = e.getName();
        if ( e.isDirectory() ) {
          continue;
        }
        if ( name.startsWith( "META-INF/maven/" ) && name.endsWith( "/pom.properties" ) && info.groupId == null ) {
          Properties p = new Properties();
          p.load( new ByteArrayInputStream( jar.readAllBytes() ) );
          info.groupId = p.getProperty( "groupId" );
          info.artifactId = p.getProperty( "artifactId" );
          info.version = p.getProperty( "version" );
        } else if ( name.startsWith( "META-INF/maven/" ) && name.endsWith( "/pom.xml" ) && pom == null ) {
          pom = jar.readAllBytes();
        } else if ( name.equals( "META-INF/MANIFEST.MF" ) ) {
          Manifest mf = new Manifest( new ByteArrayInputStream( jar.readAllBytes() ) );
          bundleLicence = mf.getMainAttributes().getValue( "Bundle-License" );
        } else if ( isLicenceFile( name ) ) {
          info.licenceFiles.put( name, jar.readAllBytes() );
        }
      }
    }
    if ( pom == null ) {
      if ( info.groupId == null ) {
        fromRepository( info );
      } else {
        fromCoordinates( info );
      }
    }
    decide( info, info.repositoryPom != null ? info.repositoryPom : pom, bundleLicence );
    elect( info );
    return info;
  }

  /**
   * Sets {@link JarInfo#elected}: an {@code elect:<groupId prefix>=<licence id>} override if one matches the jar's group
   * (the prefix names the group or a parent group), otherwise the rule in {@link Licences#elect}.
   */
  private void elect( JarInfo info ) {
    if ( info.licenceIds.size() < 2 ) {
      return;
    }
    for ( Map.Entry<String, String> o : overrides.entrySet() ) {
      if ( !o.getKey().startsWith( "elect:" ) || info.groupId == null ) {
        continue;
      }
      String prefix = o.getKey().substring( 6 );
      if ( info.groupId.equals( prefix ) || info.groupId.startsWith( prefix + "." ) ) {
        if ( !info.licenceIds.contains( o.getValue() ) ) {
          throw new IllegalStateException( "Override " + o.getKey() + "=" + o.getValue() + " elects a licence that "
            + info.coordinates() + " does not list: " + info.licenceIds );
        }
        info.elected = o.getValue();
        info.electedByOverride = true;
        return;
      }
    }
    info.elected = Licences.elect( info.licenceIds );
  }

  /** For a jar that has coordinates but no pom of its own (a classifier jar, say): the pom of those coordinates. */
  private void fromCoordinates( JarInfo info ) throws IOException {
    if ( repository == null || info.version == null ) {
      return;
    }
    Path pom = repository.resolve( info.groupId.replace( '.', '/' ) ).resolve( info.artifactId )
      .resolve( info.version ).resolve( info.artifactId + "-" + info.version + ".pom" );
    if ( Files.isRegularFile( pom ) ) {
      info.repositoryPom = Files.readAllBytes( pom );
    }
  }

  /** For a jar without Maven metadata: the coordinates and pom of the same file in the local repository. */
  private void fromRepository( JarInfo info ) throws IOException {
    List<Path> candidates = inRepository( info.fileName() );
    if ( candidates.size() != 1 ) {
      return; // none, or the same file name under several coordinates: leave it to an override
    }
    Path jar = candidates.get( 0 );
    Path versionDir = jar.getParent();
    Path artifactDir = versionDir.getParent();
    Path pom = versionDir.resolve( info.fileName().replaceAll( "\\.jar$", ".pom" ) );
    info.version = versionDir.getFileName().toString();
    info.artifactId = artifactDir.getFileName().toString();
    info.groupId = repository.relativize( artifactDir.getParent() ).toString().replace( '/', '.' );
    if ( !Files.isRegularFile( pom ) ) {
      // a classifier jar (xmlresolver-5.3.3-data.jar) shares the pom of its artifact
      pom = versionDir.resolve( info.artifactId + "-" + info.version + ".pom" );
    }
    if ( Files.isRegularFile( pom ) ) {
      info.repositoryPom = Files.readAllBytes( pom );
    }
  }

  static boolean isLicenceFile( String name ) {
    int depth = name.length() - name.replace( "/", "" ).length();
    if ( name.equalsIgnoreCase( "about.html" ) || depth == 1 && name.startsWith( "about_files/" ) ) {
      return true; // Eclipse's notices: about.html and the licence texts of what the plug-in bundles
    }
    boolean place = depth == 0 || ( depth == 1 && name.regionMatches( true, 0, "META-INF/", 0, 9 ) );
    return place && LICENCE_FILE.matcher( name ).matches() && !name.toLowerCase( Locale.ROOT ).endsWith( ".class" );
  }

  private void decide( JarInfo info, byte[] pom, String bundleLicence ) {
    String override = null;
    for ( Map.Entry<String, String> o : overrides.entrySet() ) {
      if ( o.getKey().startsWith( "path:" ) && info.path.endsWith( o.getKey().substring( 5 ) ) ) {
        override = o.getValue();
        break;
      }
    }
    if ( override == null && info.key() != null ) {
      override = overrides.get( info.key() );
    }
    if ( override == null && info.groupId != null ) {
      override = overrides.get( info.groupId + ":*" );
    }
    if ( override == null ) {
      for ( Map.Entry<String, String> o : overrides.entrySet() ) {
        if ( o.getKey().startsWith( "jar:" ) && info.fileName().startsWith( o.getKey().substring( 4 ) ) ) {
          override = o.getValue();
          break;
        }
      }
    }
    if ( override != null ) {
      set( info, "override", List.of( override ) );
      return;
    }
    if ( pom != null ) {
      List<String> names = poms.licences( pom );
      if ( !names.isEmpty() ) {
        set( info, "pom", names );
        return;
      }
    }
    if ( bundleLicence != null && !bundleLicence.isBlank() ) {
      set( info, "Bundle-License", List.of( bundleLicence.trim() ) );
      if ( Licences.allowed( info.licenceIds ) ) {
        return;
      }
    }
    for ( Map.Entry<String, byte[]> f : info.licenceFiles.entrySet() ) {
      String id = Licences.fromText( new String( f.getValue(), StandardCharsets.UTF_8 ) );
      if ( !Licences.UNKNOWN.equals( id ) ) {
        info.licenceNames.add( f.getKey() + " text" );
        info.licenceIds.add( id );
        info.source = "LICENSE text";
        return;
      }
    }
    if ( info.licenceIds.isEmpty() ) {
      info.licenceIds.add( Licences.UNKNOWN );
    }
  }

  private static void set( JarInfo info, String source, List<String> names ) {
    info.source = source;
    for ( String n : names ) {
      info.licenceNames.add( n );
      String id = Licences.normalize( n );
      info.licenceIds.add( id );
      if ( Licences.UNKNOWN.equals( id ) && names.size() > 1 ) {
        info.unrecognised.add( n );
      }
    }
  }

  static String notices( List<JarInfo> jars ) {
    // one block per artifact, listing every place it is shipped
    Map<String, List<JarInfo>> byArtifact = new TreeMap<>();
    for ( JarInfo j : jars ) {
      byArtifact.computeIfAbsent( j.key() != null ? j.coordinates() : "jar " + j.fileName(), k -> new ArrayList<>() )
        .add( j );
    }
    StringBuilder sb = new StringBuilder();
    sb.append( "Third-party software in this distribution\n" )
      .append( "==========================================\n\n" )
      .append( "Generated at build time from the jars in this package (CWDI-612). Each entry gives the artifact,\n" )
      .append( "its licence and where it is shipped. The licence and notice files that came with each jar are in\n" )
      .append( LICENCES_DIR ).append( "<artifact>/.\n\n" );
    for ( Map.Entry<String, List<JarInfo>> e : byArtifact.entrySet() ) {
      JarInfo first = e.getValue().get( 0 );
      sb.append( e.getKey() ).append( '\n' );
      if ( first.elected != null ) {
        sb.append( "  Used under: " ).append( first.elected )
          .append( first.electedByOverride ? "  (elected by a reviewed override" : "  (elected from the licences listed"
            + " below, most permissive first" )
          .append( "; a licence listed for a bundled part keeps applying to that part)\n" );
      }
      sb.append( "  Licence: " ).append( String.join( " OR ", first.licenceIds ) )
        .append( "  (" ).append( first.source ).append( ": " ).append( String.join( "; ", first.licenceNames ) )
        .append( ")\n" );
      if ( !first.licenceFiles.isEmpty() ) {
        sb.append( "  Files:   " ).append( LICENCES_DIR ).append( first.folder() ).append( "/\n" );
      }
      if ( !first.unrecognised.isEmpty() ) {
        sb.append( "  Note:    the pom also lists licence name(s) this tool does not recognise: " )
          .append( String.join( "; ", first.unrecognised ) ).append( '\n' );
      }
      for ( JarInfo j : e.getValue() ) {
        sb.append( "  Shipped: " ).append( j.path ).append( '\n' );
      }
      sb.append( '\n' );
    }
    return sb.toString();
  }
}
