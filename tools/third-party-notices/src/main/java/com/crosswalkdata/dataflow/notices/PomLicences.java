// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data
package com.crosswalkdata.dataflow.notices;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Reads the {@code <licenses>} of a pom and, when it has none, of its parents, looked up in a local Maven repository.
 */
public final class PomLicences {

  private static final int MAX_PARENTS = 12;

  private final Path repository;

  /** @param repository local Maven repository root, or {@code null} to read only the given pom */
  public PomLicences( Path repository ) {
    this.repository = repository;
  }

  /** Licence names of the pom (or its nearest parent that declares any); empty when none is found. */
  public List<String> licences( byte[] pom ) {
    byte[] current = pom;
    for ( int depth = 0; current != null && depth <= MAX_PARENTS; depth++ ) {
      Document doc = parse( current );
      if ( doc == null ) {
        return List.of();
      }
      Element project = doc.getDocumentElement();
      List<String> names = licenceNames( project );
      if ( !names.isEmpty() ) {
        return names;
      }
      current = parentPom( project );
    }
    return List.of();
  }

  private static List<String> licenceNames( Element project ) {
    List<String> names = new ArrayList<>();
    Element licenses = child( project, "licenses" );
    if ( licenses == null ) {
      return names;
    }
    NodeList list = licenses.getElementsByTagName( "license" );
    for ( int i = 0; i < list.getLength(); i++ ) {
      Element licence = (Element) list.item( i );
      String name = text( child( licence, "name" ) );
      String url = text( child( licence, "url" ) );
      String value = name != null ? name : url;
      if ( value != null && !value.isBlank() ) {
        names.add( value.trim() + ( name != null && url != null ? " (" + url.trim() + ")" : "" ) );
      }
    }
    return names;
  }

  private byte[] parentPom( Element project ) {
    Element parent = child( project, "parent" );
    if ( parent == null || repository == null ) {
      return null;
    }
    String groupId = text( child( parent, "groupId" ) );
    String artifactId = text( child( parent, "artifactId" ) );
    String version = text( child( parent, "version" ) );
    if ( groupId == null || artifactId == null || version == null ) {
      return null;
    }
    Path pom = repository.resolve( groupId.trim().replace( '.', '/' ) ).resolve( artifactId.trim() )
      .resolve( version.trim() ).resolve( artifactId.trim() + "-" + version.trim() + ".pom" );
    try {
      return Files.isRegularFile( pom ) ? Files.readAllBytes( pom ) : null;
    } catch ( IOException e ) {
      return null;
    }
  }

  private static Document parse( byte[] xml ) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware( false );
      factory.setExpandEntityReferences( false );
      factory.setFeature( "http://apache.org/xml/features/disallow-doctype-decl", true );
      DocumentBuilder builder = factory.newDocumentBuilder();
      return builder.parse( new ByteArrayInputStream( xml ) );
    } catch ( ParserConfigurationException | SAXException | IOException e ) {
      return null;
    }
  }

  private static Element child( Element parent, String name ) {
    for ( Node n = parent.getFirstChild(); n != null; n = n.getNextSibling() ) {
      if ( n instanceof Element && name.equals( n.getNodeName() ) ) {
        return (Element) n;
      }
    }
    return null;
  }

  private static String text( Element e ) {
    return e == null ? null : e.getTextContent();
  }
}
