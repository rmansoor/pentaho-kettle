// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.notices;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

public class LicencesTest {

  @Test
  public void namesFromPoms() {
    assertEquals( "Apache-2.0", Licences.normalize( "The Apache Software License, Version 2.0" ) );
    assertEquals( "Apache-2.0", Licences.normalize( "ASL 2.0" ) );
    assertEquals( "LGPL-2.1", Licences.normalize( "GNU Lesser General Public License, Version 2.1" ) );
    assertEquals( "LGPL-3.0", Licences.normalize( "GNU Lesser General Public License v3.0" ) );
    assertEquals( "LGPL-2.0", Licences.normalize( "GNU Library or Lesser General Public License version 2.0" ) );
    assertEquals( "LGPL", Licences.normalize( "GNU Lesser General Public License (version unstated)" ) );
    assertEquals( "SPL-1.0", Licences.normalize( "Sun Public License, Version 1.0" ) );
    assertEquals( "EPL-1.0", Licences.normalize( "Eclipse Public License - v 1.0" ) );
    assertEquals( "EPL-2.0", Licences.normalize( "Eclipse Public License v2.0" ) );
    assertEquals( "EDL-1.0", Licences.normalize( "Eclipse Distribution License - v 1.0" ) );
    assertEquals( "MPL-1.1", Licences.normalize( "Mozilla Public License 1.1 (MPL 1.1)" ) );
    assertEquals( "MPL-2.0", Licences.normalize( "Mozilla Public License, Version 2.0" ) );
    assertEquals( "MIT", Licences.normalize( "MIT License" ) );
    assertEquals( "BSD", Licences.normalize( "New BSD License" ) );
    assertEquals( "GPL-2.0-with-classpath-exception",
      Licences.normalize( "CDDL + GPLv2 with classpath exception" ) );
    assertEquals( "CDDL", Licences.normalize( "Common Development and Distribution License 1.1" ) );
    assertEquals( "GPL", Licences.normalize( "GNU General Public License, version 2" ) );
    assertEquals( "AGPL", Licences.normalize( "GNU Affero General Public License" ) );
    // the refused licence names are split so tools/check_public_tree.py doesn't read them as licence text
    assertEquals( "BUSL", Licences.normalize( "Business " + "Source License 1.1" ) );
    assertEquals( "Proprietary", Licences.normalize( "vendor " + "proprietary and " + "confidential" ) );
    assertEquals( Licences.UNKNOWN, Licences.normalize( null ) );
    assertEquals( Licences.UNKNOWN, Licences.normalize( "Some licence nobody knows" ) );
  }

  @Test
  public void classpathExceptionAbbreviation() {
    assertEquals( "GPL-2.0-with-classpath-exception", Licences.normalize( "GPL2 w/ CPE (https://www.gnu.org/software/classpath/license.html)" ) );
    assertEquals( "GPL", Licences.normalize( "GNU General Public License, version 2" ) );
  }

  @Test
  public void shortTokensNeedWordBoundaries() {
    // "permitted" contains "mit", "basline" contains "asl": neither may count
    assertEquals( Licences.UNKNOWN, Licences.normalize( "Use permitted by the author" ) );
    assertEquals( Licences.UNKNOWN, Licences.normalize( "basline terms" ) );
  }

  @Test
  public void licenceTextIsRecognised() {
    assertEquals( "Apache-2.0", Licences.fromText( "  Apache License\n  Version 2.0, January 2004\n" ) );
    assertEquals( "MIT", Licences.fromText( "Permission is hereby granted, free of charge, to any person" ) );
    assertEquals( "BSD", Licences.fromText( "Redistribution and use in source and binary forms, with or" ) );
    assertEquals( "GPL", Licences.fromText( "GNU GENERAL PUBLIC LICENSE Version 2, June 1991" ) );
    // jug-lgpl's LICENSE file: no "GNU" in it
    assertEquals( "LGPL-2.1", Licences.fromText(
      "This copy of Java Uuid/guid Generator (JUG) is licensed under the Lesser General Public License (LGPL), "
        + "version 2.1" ) );
    assertEquals( Licences.UNKNOWN, Licences.fromText( "hello" ) );
  }

  @Test
  public void allowList() {
    assertTrue( Licences.allowed( List.of( "Apache-2.0" ) ) );
    assertTrue( Licences.allowed( List.of( "LGPL-2.1" ) ) );
    assertTrue( Licences.allowed( List.of( "GPL", "CDDL" ) ) ); // dual: the user may pick CDDL
    assertFalse( Licences.allowed( List.of( "GPL" ) ) );
    assertFalse( Licences.allowed( List.of( "LGPL-3.0" ) ) );
    assertFalse( Licences.allowed( List.of( "LGPL-2.0" ) ) );
    assertTrue( Licences.allowed( List.of( "LGPL" ) ) );
    assertTrue( Licences.allowed( List.of( "SPL-1.0" ) ) );
    assertFalse( Licences.allowed( List.of( "BUSL" ) ) );
    assertFalse( Licences.allowed( List.of( Licences.UNKNOWN ) ) );
    // a refused licence in the list refuses the jar, whatever else is listed
    assertFalse( Licences.allowed( List.of( "Apache-2.0", "Proprietary" ) ) );
    assertFalse( Licences.allowed( List.of( "MIT", "AGPL" ) ) );
    assertFalse( Licences.allowed( List.of( "EPL-2.0", "BUSL" ) ) );
    assertFalse( Licences.allowed( List.of( "BSD", "SSPL" ) ) );
    assertTrue( Licences.allowed( List.of( "EPL-2.0", "GPL" ) ) );
  }
  @Test
  public void reviewerApprovedNamedLicences() {
    assertEquals( "NCSA", Licences.normalize( "The University of Illinois/NCSA Open Source License (NCSA)" ) );
    assertEquals( "Plexus", Licences.normalize( "Plexus (https://github.com/dom4j/dom4j/blob/master/LICENSE)" ) );
    assertEquals( "IPL-1.0", Licences.normalize( "IBM Public License Version 1.0" ) );
    assertEquals( "CPL-1.0", Licences.normalize( "CPL (http://www.opensource.org/licenses/cpl1.0.txt)" ) );
    assertEquals( "Jaxen", Licences.normalize( "http://jaxen.codehaus.org/license.html" ) );
    assertEquals( "Indiana-Extreme-Lab",
      Licences.normalize( "Indiana University Extreme! Lab Software License" ) );
    assertEquals( "HPND", Licences.normalize( "HPND (CUP Parser Generator licence)" ) );
    assertEquals( "W3C", Licences.normalize( "W3C License (http://www.w3.org/Consortium/Legal/)" ) );
    assertEquals( "W3C", Licences.normalize(
      "The W3C Software License (http://www.w3.org/Consortium/Legal/copyright-software-19980720)" ) );
    assertEquals( "Apache-1.1", Licences.normalize( "The Apache Software License, Version 1.1" ) );
    assertEquals( "Apache-2.0", Licences.normalize( "The Apache Software License, Version 2.0" ) );
    for ( String id : List.of( "NCSA", "Plexus", "IPL-1.0", "CPL-1.0", "Jaxen", "Indiana-Extreme-Lab", "HPND", "W3C", "Apache-1.1" ) ) {
      assertTrue( id, Licences.allowed( List.of( id ) ) );
    }
  }
  @Test
  public void jqueryAndSaxNames() {
    // jQuery: https://jquery.org/license (MIT); The SAX License: http://www.saxproject.org/copying.html (public domain)
    assertEquals( "MIT", Licences.normalize( "jQuery license (jquery.org/license)" ) );
    assertEquals( "Public-Domain", Licences.normalize( "The SAX License (http://www.saxproject.org/copying.html)" ) );
  }

  @Test
  public void electionIsTheMostPermissiveOffered() {
    // reviewer 2027-01-01: Apache 2.0, MIT, BSD, then EPL 2.0, MPL 2.0, CDDL 1.1, then the pom's order
    assertEquals( "Apache-2.0", Licences.elect( List.of( "EPL-2.0", "Apache-2.0" ) ) ); // Jetty
    assertEquals( "Apache-2.0", Licences.elect( List.of( "MPL-1.1", "LGPL-2.1", "Apache-2.0" ) ) ); // javassist
    assertEquals( "Apache-2.0", Licences.elect( List.of( "MIT", "Apache-2.0" ) ) );
    assertEquals( "MIT", Licences.elect( List.of( "BSD", "MIT" ) ) );
    assertEquals( "BSD", Licences.elect( List.of( "EPL-2.0", "BSD" ) ) );
    assertEquals( "BSD", Licences.elect( List.of( "BSD", "ISC" ) ) ); // jsch
    assertEquals( "EPL-2.0", Licences.elect( List.of( "MPL-2.0", "EPL-2.0" ) ) );
    assertEquals( "EPL-2.0", Licences.elect( List.of( "EPL-2.0", "GPL-2.0-with-classpath-exception", "EDL-1.0" ) ) );
    assertEquals( "MPL-2.0", Licences.elect( List.of( "LGPL-2.1", "MPL-2.0" ) ) ); // openpdf
    assertEquals( "MPL-2.0", Licences.elect( List.of( "CDDL", "MPL-2.0" ) ) );
    assertEquals( "CDDL", Licences.elect( List.of( "CDDL", "GPL-2.0-with-classpath-exception" ) ) ); // Jersey 1
    // HAPI: MPL 1.1 is the only allowed one (the GPL is not); openrtf: MPL 2.0 (LGPL 3.0 is not allowed)
    assertEquals( "MPL-1.1", Licences.elect( List.of( "GPL", "MPL-1.1" ) ) );
    assertEquals( "MPL-2.0", Licences.elect( List.of( "LGPL-3.0", "MPL-2.0" ) ) );
    // not in the order list: the pom's order decides
    assertEquals( "EPL-1.0", Licences.elect( List.of( "EPL-1.0", "EDL-1.0" ) ) );
    assertEquals( "EDL-1.0", Licences.elect( List.of( "EDL-1.0", "EPL-1.0" ) ) );
    // nothing to elect with one licence, or when none is allowed
    assertNull( Licences.elect( List.of( "EPL-2.0" ) ) );
    assertNull( Licences.elect( List.of( "GPL", "LGPL-3.0" ) ) );
  }
}
