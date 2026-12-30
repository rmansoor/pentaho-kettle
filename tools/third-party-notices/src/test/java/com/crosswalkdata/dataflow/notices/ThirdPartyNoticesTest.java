// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.notices;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ThirdPartyNoticesTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  private static byte[] utf8( String s ) {
    return s.getBytes( StandardCharsets.UTF_8 );
  }

  private static byte[] zip( Map<String, byte[]> entries ) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try ( ZipOutputStream out = new ZipOutputStream( bytes ) ) {
      for ( Map.Entry<String, byte[]> e : entries.entrySet() ) {
        out.putNextEntry( new ZipEntry( e.getKey() ) );
        out.write( e.getValue() );
        out.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  private static byte[] mavenJar( String g, String a, String v, String pomBody, Map<String, byte[]> extra )
    throws IOException {
    Map<String, byte[]> e = new LinkedHashMap<>();
    e.put( "META-INF/maven/" + g + "/" + a + "/pom.properties",
      utf8( "groupId=" + g + "\nartifactId=" + a + "\nversion=" + v + "\n" ) );
    e.put( "META-INF/maven/" + g + "/" + a + "/pom.xml", utf8( "<project>" + pomBody + "</project>" ) );
    e.put( "x/A.class", new byte[] { 1 } );
    e.putAll( extra );
    return zip( e );
  }

  private static String licence( String name ) {
    return "<licenses><license><name>" + name + "</name></license></licenses>";
  }

  private static Map<String, byte[]> read( Path zip ) throws IOException {
    Map<String, byte[]> out = new TreeMap<>();
    try ( ZipInputStream in = new ZipInputStream( Files.newInputStream( zip ) ) ) {
      for ( ZipEntry e; ( e = in.getNextEntry() ) != null; ) {
        out.put( e.getName(), in.readAllBytes() );
      }
    }
    return out;
  }

  @Test
  public void writesNoticesAndKeepsUpstreamFiles() throws IOException {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put( "data-integration/spoon.sh", utf8( "#!/bin/sh" ) );
    entries.put( "data-integration/lib/commons-a-1.0.jar", mavenJar( "org.example", "commons-a", "1.0",
      licence( "The Apache Software License, Version 2.0" ),
      Map.of( "META-INF/NOTICE.txt", utf8( "Commons A\nCopyright The Example Foundation" ),
        "META-INF/LICENSE.txt", utf8( "Apache License\nVersion 2.0" ) ) ) );
    entries.put( "data-integration/plugins/p/lib/commons-a-1.0.jar", mavenJar( "org.example", "commons-a", "1.0",
      licence( "Apache-2.0" ), Map.of() ) );
    Path z = tmp.newFile( "client.zip" ).toPath();
    Files.write( z, zip( entries ) );

    List<ThirdPartyNotices.JarInfo> jars = new ThirdPartyNotices( null, Map.of() ).process( z );
    assertEquals( 2, jars.size() );
    assertTrue( ThirdPartyNotices.refused( jars ).isEmpty() );

    Map<String, byte[]> out = read( z );
    assertTrue( out.containsKey( "data-integration/spoon.sh" ) );
    String notices = new String( out.get( "data-integration/THIRD-PARTY-NOTICES.txt" ), StandardCharsets.UTF_8 );
    assertTrue( notices, notices.contains( "org.example:commons-a:1.0" ) );
    assertTrue( notices, notices.contains( "Licence: Apache-2.0" ) );
    assertTrue( notices, notices.contains( "Shipped: data-integration/lib/commons-a-1.0.jar" ) );
    assertTrue( notices, notices.contains( "Shipped: data-integration/plugins/p/lib/commons-a-1.0.jar" ) );
    assertNotNull( out.get( "data-integration/licenses/org.example_commons-a_1.0/META-INF_NOTICE.txt" ) );
    assertNotNull( out.get( "data-integration/licenses/org.example_commons-a_1.0/META-INF_LICENSE.txt" ) );
  }

  @Test
  public void secondRunReplacesTheNotices() throws IOException {
    Path z = tmp.newFile( "client.zip" ).toPath();
    Files.write( z, zip( Map.of( "data-integration/lib/a.jar",
      mavenJar( "g", "a", "1", licence( "MIT License" ), Map.of() ) ) ) );
    ThirdPartyNotices tool = new ThirdPartyNotices( null, Map.of() );
    tool.process( z );
    tool.process( z );
    long count = read( z ).keySet().stream().filter( k -> k.endsWith( "THIRD-PARTY-NOTICES.txt" ) ).count();
    assertEquals( 1, count );
  }

  @Test
  public void parentPomSuppliesTheLicence() throws IOException {
    Path repo = tmp.newFolder( "repo" ).toPath();
    Path parent = repo.resolve( "org/example/parent/7" );
    Files.createDirectories( parent );
    Files.write( parent.resolve( "parent-7.pom" ), utf8( "<project>" + licence( "Eclipse Public License 2.0" )
      + "</project>" ) );
    byte[] child = mavenJar( "org.example", "child", "1", "<parent><groupId>org.example</groupId>"
      + "<artifactId>parent</artifactId><version>7</version></parent>", Map.of() );

    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( repo, Map.of() ).scanJar( "lib/child-1.jar", child );
    assertEquals( "pom", info.source );
    assertEquals( List.of( "EPL-2.0" ), List.copyOf( info.licenceIds ) );
  }

  @Test
  public void unknownAndGplJarsAreRefused() throws Exception {
    Path z = tmp.newFile( "client.zip" ).toPath();
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put( "d/lib/gpl.jar", mavenJar( "g", "gpl", "1", licence( "GNU General Public License v2" ), Map.of() ) );
    entries.put( "d/lib/mystery.jar", zip( Map.of( "x/B.class", new byte[] { 2 } ) ) );
    Files.write( z, zip( entries ) );
    try {
      ThirdPartyNotices.main( new String[] { z.toString() } );
      fail( "expected the GPL and the unknown jar to be refused" );
    } catch ( IllegalStateException e ) {
      assertTrue( e.getMessage(), e.getMessage().contains( "d/lib/gpl.jar" ) );
      assertTrue( e.getMessage(), e.getMessage().contains( "d/lib/mystery.jar" ) );
    }
  }

  @Test
  public void overridesDecideFirst() throws IOException {
    Path z = tmp.newFile( "client.zip" ).toPath();
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put( "d/lib/gpl.jar", mavenJar( "g", "gpl", "1", licence( "GNU General Public License v2" ), Map.of() ) );
    entries.put( "d/lib/mystery-2.jar", zip( Map.of( "x/B.class", new byte[] { 2 } ) ) );
    Files.write( z, zip( entries ) );
    Path overrides = tmp.newFile( "overrides.properties" ).toPath();
    Files.write( overrides, utf8( "# reviewed\ng:gpl=CDDL 1.1 (dual licensed, upstream pom lists only GPL)\n"
      + "jar:mystery-=The MIT License\n" ) );

    List<ThirdPartyNotices.JarInfo> jars =
      new ThirdPartyNotices( null, ThirdPartyNotices.readOverrides( overrides ) ).process( z );
    assertTrue( ThirdPartyNotices.refused( jars ).isEmpty() );
    for ( ThirdPartyNotices.JarInfo j : jars ) {
      assertEquals( "override", j.source );
    }
  }

  @Test
  public void bundleLicenceAndLicenceTextAreFallbacks() throws IOException {
    ThirdPartyNotices tool = new ThirdPartyNotices( null, Map.of() );
    byte[] osgi = zip( Map.of( "META-INF/MANIFEST.MF",
      utf8( "Manifest-Version: 1.0\nBundle-License: https://opensource.org/licenses/BSD-3-Clause\n" ) ) );
    assertEquals( List.of( "BSD" ), List.copyOf( tool.scanJar( "a.jar", osgi ).licenceIds ) );

    byte[] text = zip( Map.of( "LICENSE", utf8( "Permission is hereby granted, free of charge, to any person" ) ) );
    ThirdPartyNotices.JarInfo info = tool.scanJar( "b.jar", text );
    assertEquals( "LICENSE text", info.source );
    assertEquals( List.of( "MIT" ), List.copyOf( info.licenceIds ) );
  }

  @Test
  public void onlyTopLevelAndMetaInfFilesCountAsLicenceFiles() {
    assertTrue( ThirdPartyNotices.isLicenceFile( "LICENSE" ) );
    assertTrue( ThirdPartyNotices.isLicenceFile( "META-INF/NOTICE.txt" ) );
    assertTrue( ThirdPartyNotices.isLicenceFile( "META-INF/LICENSE-notice.md" ) );
    assertFalse( ThirdPartyNotices.isLicenceFile( "org/foo/LicenseManager.class" ) );
    assertFalse( ThirdPartyNotices.isLicenceFile( "META-INF/maven/g/a/LICENSE" ) );
    assertFalse( ThirdPartyNotices.isLicenceFile( "README" ) );
  }
  @Test
  public void relativeZipPathWorks() throws IOException {
    Path z = tmp.newFile( "rel.zip" ).toPath();
    Files.write( z, zip( Map.of( "d/lib/a.jar", mavenJar( "g", "a", "1", licence( "MIT License" ), Map.of() ) ) ) );
    Path relative = Path.of( "" ).toAbsolutePath().relativize( z );
    assertEquals( 1, new ThirdPartyNotices( null, Map.of() ).process( relative ).size() );
  }
  @Test
  public void jarWithoutMetadataIsFoundInTheRepository() throws IOException {
    Path repo = tmp.newFolder( "repo2" ).toPath();
    Path dir = repo.resolve( "com/h2database/h2/2.3.232" );
    Files.createDirectories( dir );
    Files.write( dir.resolve( "h2-2.3.232.jar" ), new byte[] { 0 } );
    Files.write( dir.resolve( "h2-2.3.232.pom" ), utf8( "<project>" + licence( "MPL 2.0" ) + "</project>" ) );
    byte[] bare = zip( Map.of( "org/h2/Driver.class", new byte[] { 3 } ) );

    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( repo, Map.of() ).scanJar( "lib/h2-2.3.232.jar", bare );
    assertEquals( "com.h2database:h2:2.3.232", info.coordinates() );
    assertEquals( List.of( "MPL-2.0" ), List.copyOf( info.licenceIds ) );
  }

  @Test
  public void groupWildcardOverride() throws IOException {
    byte[] own = mavenJar( "pentaho-kettle", "kettle-core", "3.0.0", "", Map.of() );
    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( null, Map.of( "pentaho-kettle:*", "Apache-2.0" ) )
      .scanJar( "lib/kettle-core-3.0.0.jar", own );
    assertEquals( "override", info.source );
    assertEquals( List.of( "Apache-2.0" ), List.copyOf( info.licenceIds ) );
  }
}
