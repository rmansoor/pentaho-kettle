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

  @Test
  public void classifierJarUsesThePomOfItsCoordinates() throws IOException {
    Path repo = tmp.newFolder( "repo3" ).toPath();
    Path dir = repo.resolve( "org/xmlresolver/xmlresolver/5.3.3" );
    Files.createDirectories( dir );
    Files.write( dir.resolve( "xmlresolver-5.3.3.pom" ),
      utf8( "<project>" + licence( "Apache License version 2.0" ) + "</project>" ) );
    // the data jar has coordinates in its pom.properties but no pom.xml, and there is no xmlresolver-5.3.3-data.pom
    byte[] dataJar = zip( Map.of( "META-INF/maven/org.xmlresolver/xmlresolver/pom.properties",
      utf8( "groupId=org.xmlresolver\nartifactId=xmlresolver\nversion=5.3.3\n" ), "org/xmlresolver/catalog.xml",
      new byte[] { 1 } ) );

    ThirdPartyNotices.JarInfo info =
      new ThirdPartyNotices( repo, Map.of() ).scanJar( "lib/xmlresolver-5.3.3-data.jar", dataJar );
    assertEquals( "pom", info.source );
    assertEquals( List.of( "Apache-2.0" ), List.copyOf( info.licenceIds ) );
  }

  @Test
  public void pathOverridesTellRenamedJarsApart() throws IOException {
    byte[] bare = zip( Map.of( "org/eclipse/swt/Display.class", new byte[] { 4 } ) );
    ThirdPartyNotices tool = new ThirdPartyNotices( null, Map.of(
      "path:libswt/linux/x86/swt.jar", "Eclipse Public License - v 1.0",
      "path:libswt/win64/swt.jar", "Eclipse Public License - v 2.0" ) );
    assertEquals( List.of( "EPL-1.0" ),
      List.copyOf( tool.scanJar( "data-integration/libswt/linux/x86/swt.jar", bare ).licenceIds ) );
    assertEquals( List.of( "EPL-2.0" ),
      List.copyOf( tool.scanJar( "data-integration/libswt/win64/swt.jar", bare ).licenceIds ) );
    // a path that is not listed is not decided by the overrides: "win64_java8" doesn't end in "libswt/win64/swt.jar"
    assertEquals( List.of( Licences.UNKNOWN ),
      List.copyOf( tool.scanJar( "data-integration/libswt/win64_java8/swt.jar", bare ).licenceIds ) );
  }

  @Test
  public void eclipseAboutFilesAreKept() throws IOException {
    byte[] swt = zip( Map.of( "about.html", utf8( "<html>Eclipse Public License Version 1.0</html>" ),
      "about_files/mpl-v20.txt", utf8( "Mozilla Public License Version 2.0" ), "org/eclipse/swt/Display.class",
      new byte[] { 4 } ) );
    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( null, Map.of() ).scanJar( "lib/swt.jar", swt );
    assertTrue( info.licenceFiles.containsKey( "about.html" ) );
    assertTrue( info.licenceFiles.containsKey( "about_files/mpl-v20.txt" ) );
    assertTrue( ThirdPartyNotices.isLicenceFile( "about_files/lgpl-v21.txt" ) );
    assertFalse( ThirdPartyNotices.isLicenceFile( "about_files/deeper/x.txt" ) );
    assertFalse( ThirdPartyNotices.isLicenceFile( "org/about.html" ) );
  }

  @Test
  public void classifierJarWithoutMetadataFindsTheArtifactPom() throws IOException {
    Path repo = tmp.newFolder( "repo4" ).toPath();
    Path dir = repo.resolve( "org/xmlresolver/xmlresolver/5.3.3" );
    Files.createDirectories( dir );
    Files.write( dir.resolve( "xmlresolver-5.3.3-data.jar" ), new byte[] { 0 } );
    Files.write( dir.resolve( "xmlresolver-5.3.3.pom" ),
      utf8( "<project>" + licence( "Apache License version 2.0" ) + "</project>" ) );
    // the shipped data jar has only a manifest: no pom.properties, no pom.xml
    byte[] dataJar = zip( Map.of( "META-INF/MANIFEST.MF", utf8( "Manifest-Version: 1.0\n" ) ) );

    ThirdPartyNotices.JarInfo info =
      new ThirdPartyNotices( repo, Map.of() ).scanJar( "lib/xmlresolver-5.3.3-data.jar", dataJar );
    assertEquals( "org.xmlresolver:xmlresolver:5.3.3", info.coordinates() );
    assertEquals( List.of( "Apache-2.0" ), List.copyOf( info.licenceIds ) );
  }

  @Test
  public void aRefusedLicenceNextToAnAllowedOneStillRefuses() throws IOException {
    byte[] jar = mavenJar( "g", "mixed", "1", "<licenses><license><name>Apache License, Version 2.0</name></license>"
      + "<license><name>Vendor " + "proprietary and " + "confidential</name></license></licenses>", Map.of() );
    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( null, Map.of() ).scanJar( "lib/mixed-1.jar", jar );
    assertTrue( info.licenceIds.toString(), info.licenceIds.contains( "Apache-2.0" ) );
    assertEquals( 1, ThirdPartyNotices.refused( List.of( info ) ).size() );
  }

  @Test
  public void unrecognisedNameNextToKnownOnesIsNoted() throws IOException {
    byte[] jar = mavenJar( "g", "bundled", "1", "<licenses><license><name>MIT license</name></license>"
      + "<license><name>Acme Community Licence 3</name></license></licenses>", Map.of() );
    ThirdPartyNotices.JarInfo info = new ThirdPartyNotices( null, Map.of() ).scanJar( "lib/bundled-1.jar", jar );
    assertTrue( ThirdPartyNotices.refused( List.of( info ) ).isEmpty() );
    assertEquals( List.of( "Acme Community Licence 3" ), info.unrecognised );
    String notices = ThirdPartyNotices.notices( List.of( info ) );
    assertTrue( notices, notices.contains( "does not recognise: Acme Community Licence 3" ) );
  }
  @Test
  public void noticesRecordTheElectionAndKeepTheAlternatives() throws IOException {
    byte[] hapi = mavenJar( "ca.uhn.hapi", "hapi-base", "1.1", "<licenses><license><name>Mozilla Public License 1.1"
      + "</name></license><license><name>GNU General Public License</name></license></licenses>", Map.of() );
    byte[] plain = mavenJar( "org.example", "plain", "1", licence( "Apache License, Version 2.0" ), Map.of() );
    ThirdPartyNotices tool = new ThirdPartyNotices( null, Map.of() );
    String notices = ThirdPartyNotices.notices(
      List.of( tool.scanJar( "lib/hapi-base-1.1.jar", hapi ), tool.scanJar( "lib/plain-1.jar", plain ) ) );
    int hapiAt = notices.indexOf( "ca.uhn.hapi:hapi-base:1.1" );
    int plainAt = notices.indexOf( "org.example:plain:1" );
    String hapiBlock = notices.substring( hapiAt, plainAt > hapiAt ? plainAt : notices.length() );
    String plainBlock = notices.substring( plainAt, plainAt > hapiAt ? notices.length() : hapiAt );
    assertTrue( hapiBlock, hapiBlock.contains( "Used under: MPL-1.1" ) );
    assertTrue( hapiBlock, hapiBlock.indexOf( "Used under" ) < hapiBlock.indexOf( "Licence: " ) );
    assertTrue( hapiBlock, hapiBlock.contains( "Licence: MPL-1.1 OR GPL" ) ); // the alternatives stay listed
    assertFalse( plainBlock, plainBlock.contains( "Used under" ) );
  }
  private static String offers( String... names ) {
    StringBuilder sb = new StringBuilder( "<licenses>" );
    for ( String n : names ) {
      sb.append( "<license><name>" ).append( n ).append( "</name></license>" );
    }
    return sb.append( "</licenses>" ).toString();
  }

  @Test
  public void electionRuleAndGroupOverride() throws IOException {
    // Jersey 2 lists EPL 2.0 and, for bundled parts, Apache 2.0: the rule would pick Apache, the override pins EPL
    byte[] jersey = mavenJar( "org.glassfish.jersey.core", "jersey-client", "2.38",
      offers( "EPL 2.0", "Apache License, 2.0", "MIT license" ), Map.of() );
    byte[] jetty = mavenJar( "org.eclipse.jetty", "jetty-http", "12", offers( "EPL-2.0", "Apache-2.0" ), Map.of() );
    ThirdPartyNotices rule = new ThirdPartyNotices( null, Map.of() );
    assertEquals( "Apache-2.0", rule.scanJar( "lib/jersey-client.jar", jersey ).elected );
    assertEquals( "Apache-2.0", rule.scanJar( "lib/jetty-http.jar", jetty ).elected );

    ThirdPartyNotices pinned = new ThirdPartyNotices( null, Map.of( "elect:org.glassfish.jersey", "EPL-2.0" ) );
    ThirdPartyNotices.JarInfo info = pinned.scanJar( "lib/jersey-client.jar", jersey );
    assertEquals( "EPL-2.0", info.elected );
    assertTrue( info.electedByOverride );
    String notices = ThirdPartyNotices.notices( List.of( info ) );
    assertTrue( notices, notices.contains( "Used under: EPL-2.0  (elected by a reviewed override" ) );
    // the prefix names a group or a parent group, not a string prefix: org.glassfish.jersey doesn't match "…jerseyfoo"
    byte[] other = mavenJar( "org.glassfish.jerseyfoo", "x", "1", offers( "EPL 2.0", "Apache License, 2.0" ), Map.of() );
    assertEquals( "Apache-2.0", pinned.scanJar( "lib/x.jar", other ).elected );
    // Jetty isn't affected by the Jersey override
    assertEquals( "Apache-2.0", pinned.scanJar( "lib/jetty-http.jar", jetty ).elected );
  }

  @Test
  public void electionOverrideMustNameALicenceTheJarLists() throws IOException {
    byte[] jar = mavenJar( "org.example", "x", "1", offers( "EPL 2.0", "Apache License, 2.0" ), Map.of() );
    try {
      new ThirdPartyNotices( null, Map.of( "elect:org.example", "MPL-2.0" ) ).scanJar( "lib/x.jar", jar );
      fail( "an override that names a licence the jar does not list must fail" );
    } catch ( IllegalStateException expected ) {
      assertTrue( expected.getMessage(), expected.getMessage().contains( "does not list" ) );
    }
  }
}
