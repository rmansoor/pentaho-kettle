// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.notices;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Maps the free-text licence names found in poms, manifests and LICENSE files to short identifiers, and decides
 * which ones the public build may ship.
 */
public final class Licences {

  public static final String UNKNOWN = "UNKNOWN";

  /**
   * Licences a shipped jar may carry (CWDI-612). The user's rule (2026-12-29): Apache-2.0, LGPL-2.1, EPL, MPL, JSON.
   * Confirmed by the reviewer for binary redistribution with their notices (2026-12-30): BSD, MIT, ISC, Zlib,
   * CC0/public domain, Bouncy Castle, Unicode/ICU, EDL-1.0, CDDL-1.0/1.1, GPL-2.0 with classpath exception, and
   * NCSA, Plexus (dom4j, BSD-style), Jaxen (BSD-style), Indiana Extreme Lab (BSD-style with attribution), CPL-1.0
   * and IPL-1.0; HPND (the CUP parser generator licence, javacup) on 2026-12-30 13:57. The user, 2026-12-30 14:38:
   * LGPL with an unstated version for unmodified jars (shipped with their licence texts), and SPL-1.0 (NetBeans
   * MDR). LGPL-2.0 and LGPL-3.0 stay off the list; an "or any later version" LGPL-2.0 jar is elected as 2.1 by an
   * override. Reviewer 2026-12-31: W3C Software Notice and License (flute, sac) and Apache-1.1 (avalon-framework 4.1.5),
   * permissive and in the same class as BSD and MIT.
   */
  static final Set<String> ALLOWED = Set.of(
    "Apache-2.0", "LGPL-2.1", "EPL-1.0", "EPL-2.0", "EDL-1.0", "MPL-1.1", "MPL-2.0", "JSON", "BSD", "MIT",
    "CDDL", "GPL-2.0-with-classpath-exception", "Public-Domain", "CC0-1.0", "Bouncy-Castle", "Unicode-ICU",
    "ISC", "Zlib", "NCSA", "Plexus", "Jaxen", "Indiana-Extreme-Lab", "CPL-1.0", "IPL-1.0", "HPND", "LGPL", "SPL-1.0", "W3C", "Apache-1.1" );

  private Licences() {
  }

  /** Short identifier for a licence name or URL; {@link #UNKNOWN} when nothing matches. */
  public static String normalize( String text ) {
    if ( text == null || text.isBlank() ) {
      return UNKNOWN;
    }
    String t = text.toLowerCase( Locale.ROOT ).replaceAll( "[\\s,_-]+", " " ).trim();
    // order matters: the more specific names first
    if ( t.contains( "business source" ) || t.matches( ".*\\bbsl\\b.*" ) || t.contains( "busl" ) ) {
      return "BUSL";
    }
    if ( t.contains( "proprietary" ) || t.contains( "confidential" ) || t.contains( "commercial" ) ) {
      return "Proprietary";
    }
    if ( t.contains( "server side public" ) || t.contains( "sspl" ) ) {
      return "SSPL";
    }
    if ( t.contains( "affero" ) || t.contains( "agpl" ) ) {
      return "AGPL";
    }
    if ( t.contains( "classpath exception" ) || t.contains( "classpath extension" ) || t.matches( ".*\\bcpe\\b.*" ) ) {
      return "GPL-2.0-with-classpath-exception";
    }
    if ( t.contains( "lesser" ) || t.contains( "lgpl" ) || t.contains( "library general public" ) ) {
      if ( t.contains( "2.1" ) ) {
        return "LGPL-2.1";
      }
      if ( t.matches( ".*\\b(version |v)?3(\\.0)?\\b.*" ) ) {
        return "LGPL-3.0";
      }
      if ( t.matches( ".*\\b(version |v)?2(\\.0)?\\b.*" ) ) {
        return "LGPL-2.0";
      }
      return "LGPL"; // version not stated
    }
    if ( t.contains( "cddl" ) || t.contains( "common development and distribution" ) ) {
      return "CDDL";
    }
    if ( t.contains( "gpl" ) || t.contains( "general public license" ) ) {
      return "GPL";
    }
    // named licences decided by the reviewer (2026-12-30)
    if ( t.contains( "sun public license" ) || t.matches( ".*\\bspl\\b.*" ) ) {
      return "SPL-1.0";
    }
    // jQuery's licence is MIT (https://jquery.org/license), named by some poms that list Jersey's bundled content
    if ( t.matches( ".*\\bjquery\\b.*" ) ) {
      return "MIT";
    }
    // "The SAX License" is public domain (http://www.saxproject.org/copying.html), named by xml-apis
    if ( t.contains( "sax license" ) || t.contains( "saxproject.org" ) ) {
      return "Public-Domain";
    }
    if ( t.matches( ".*\\bw3c\\b.*" ) ) {
      return "W3C";
    }
    if ( t.contains( "historical permission" ) || t.matches( ".*\\bhpnd\\b.*" ) ) {
      return "HPND";
    }
    if ( t.contains( "ncsa" ) || t.contains( "university of illinois" ) ) {
      return "NCSA";
    }
    if ( t.contains( "plexus" ) ) {
      return "Plexus";
    }
    if ( t.contains( "extreme! lab" ) || t.contains( "extreme lab" ) || t.contains( "indiana university" ) ) {
      return "Indiana-Extreme-Lab";
    }
    if ( t.contains( "jaxen" ) ) {
      return "Jaxen";
    }
    if ( t.contains( "ibm public license" ) || t.matches( ".*\\bipl\\b.*" ) ) {
      return "IPL-1.0";
    }
    if ( t.contains( "common public license" ) || t.matches( ".*\\bcpl\\b.*" ) || t.contains( "cpl1.0" ) ) {
      return "CPL-1.0";
    }
    if ( t.contains( "apache" ) || t.matches( ".*\\b(asf|asl)\\b.*" ) ) {
      return t.contains( "1.1" ) && !t.contains( "2" ) ? "Apache-1.1" : "Apache-2.0";
    }
    if ( t.contains( "eclipse distribution" ) || t.matches( ".*\\bedl\\b.*" ) ) {
      return "EDL-1.0";
    }
    if ( t.contains( "eclipse public" ) || t.matches( ".*\\bepl\\b.*" ) ) {
      return t.contains( "2" ) ? "EPL-2.0" : "EPL-1.0";
    }
    if ( t.contains( "mozilla" ) || t.matches( ".*\\bmpl\\b.*" ) ) {
      return t.contains( "1.1" ) ? "MPL-1.1" : "MPL-2.0";
    }
    if ( t.contains( "json license" ) || t.equals( "json" ) ) {
      return "JSON";
    }
    if ( t.contains( "bouncy castle" ) ) {
      return "Bouncy-Castle";
    }
    if ( t.contains( "unicode" ) || t.contains( "icu license" ) ) {
      return "Unicode-ICU";
    }
    if ( t.matches( ".*\\bmit\\b.*" ) || t.contains( "expat" ) ) {
      return "MIT";
    }
    if ( t.matches( ".*\\bbsd\\b.*" ) ) {
      return "BSD";
    }
    if ( t.matches( ".*\\bisc\\b.*" ) ) {
      return "ISC";
    }
    if ( t.contains( "zlib" ) ) {
      return "Zlib";
    }
    if ( t.contains( "cc0" ) ) {
      return "CC0-1.0";
    }
    if ( t.contains( "public domain" ) ) {
      return "Public-Domain";
    }
    return UNKNOWN;
  }

  /** Recognises a licence from the start of a LICENSE file's text. */
  public static String fromText( String text ) {
    if ( text == null ) {
      return UNKNOWN;
    }
    String head = text.length() > 4000 ? text.substring( 0, 4000 ) : text;
    String t = head.toLowerCase( Locale.ROOT );
    if ( t.contains( "apache license" ) && t.contains( "version 2.0" ) ) {
      return "Apache-2.0";
    }
    if ( t.contains( "permission is hereby granted, free of charge" ) ) {
      return "MIT";
    }
    if ( t.contains( "redistribution and use in source and binary forms" ) ) {
      return "BSD";
    }
    if ( t.contains( "eclipse public license" ) ) {
      return t.contains( "version 2.0" ) || t.contains( "v 2.0" ) ? "EPL-2.0" : "EPL-1.0";
    }
    if ( t.contains( "mozilla public license" ) ) {
      return t.contains( "version 1.1" ) ? "MPL-1.1" : "MPL-2.0";
    }
    if ( t.contains( "lesser general public license" ) ) {
      return t.contains( "version 3" ) ? "LGPL-3.0" : "LGPL-2.1";
    }
    if ( t.contains( "gnu general public license" ) ) {
      return t.contains( "classpath exception" ) ? "GPL-2.0-with-classpath-exception" : "GPL";
    }
    if ( t.contains( "common development and distribution license" ) ) {
      return "CDDL";
    }
    return UNKNOWN;
  }

  /**
   * The order in which one licence is elected when a jar offers several that are allowed (reviewer 2026-12-31: MPL 1.1
   * for HAPI, MPL 2.0 for openrtf, EPL 2.0 for the Jakarta, Glassfish and Jersey jars). HAPI and openrtf have only one
   * allowed alternative (the GPL and LGPL 3.0 ones are not on the list); the others list EPL 2.0 first.
   */
  static final List<String> ELECTION_ORDER = List.of( "EPL-2.0", "Apache-2.0", "MPL-2.0", "MPL-1.1", "EPL-1.0", "LGPL-2.1",
    "EDL-1.0", "BSD", "MIT", "CDDL", "GPL-2.0-with-classpath-exception", "Public-Domain" );

  /**
   * The licence a jar is used under when its list offers more than one, or {@code null} when it offers one (or none of
   * them is allowed). Licences in {@link #DENIED} are never elected.
   */
  public static String elect( Collection<String> ids ) {
    if ( ids.size() < 2 ) {
      return null;
    }
    for ( String preferred : ELECTION_ORDER ) {
      if ( ids.contains( preferred ) ) {
        return preferred;
      }
    }
    for ( String id : ids ) {
      if ( ALLOWED.contains( id ) ) {
        return id;
      }
    }
    return null;
  }

  /**
   * Licences that refuse a jar even when another licence in the same list is allowed: a pom that lists one of these
   * next to an open licence is either listing the licences of different parts of the jar or offering them as
   * alternatives, and in both cases a reviewer has to decide (an override says so).
   */
  static final Set<String> DENIED = Set.of( "BUSL", "Proprietary", "AGPL", "SSPL" );

  /**
   * A jar may ship when at least one of its licences is allowed (dual licensing lets the user choose) and none of
   * them is in {@link #DENIED}.
   */
  public static boolean allowed( Collection<String> ids ) {
    boolean any = false;
    for ( String id : ids ) {
      if ( DENIED.contains( id ) ) {
        return false;
      }
      any |= ALLOWED.contains( id );
    }
    return any;
  }
}
