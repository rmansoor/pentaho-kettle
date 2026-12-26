/*! ******************************************************************************
 *
 * Pentaho Data Integration
 *
 * Copyright (C) 2026 by Hitachi Vantara : http://www.pentaho.com
 *
 *******************************************************************************
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/** CWDI-461: the worker package's service files start it again whenever it stops and run it as its own account. */
public class WorkerPackageServiceFilesTest {

  private static final Path WORKER = Path.of( "../../../assemblies/worker/src/main/worker" );

  @Test
  public void systemdStartsItAgainAlwaysAsItsOwnUser() throws Exception {
    List<String> unit = Files.readAllLines( WORKER.resolve( "linux/helix-worker.service" ) );
    for ( String line : new String[] { "Restart=always", "RestartSec=5", "StartLimitIntervalSec=0", "User=helix-worker",
      "ExecStart=@DIR@/worker.sh", "NoNewPrivileges=true" } ) {
      assertTrue( line, unit.contains( line ) );
    }
  }

  @Test
  public void winswStartsItAgainOnEveryFailureAsItsVirtualAccount() throws Exception {
    DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
    f.setFeature( "http://apache.org/xml/features/disallow-doctype-decl", true );
    Document xml = f.newDocumentBuilder().parse( WORKER.resolve( "windows/helix-worker.xml" ).toFile() );
    Element service = xml.getDocumentElement();
    assertEquals( "helix-worker", text( service, "id" ) );
    assertEquals( "%BASE%\\worker.bat", text( service, "executable" ) );
    assertEquals( "NT SERVICE", text( service, "domain" ) );
    assertEquals( "helix-worker", text( service, "user" ) );
    // one onfailure element: WinSW repeats the last one for every later failure
    assertEquals( 1, service.getElementsByTagName( "onfailure" ).getLength() );
    assertEquals( "restart", ( (Element) service.getElementsByTagName( "onfailure" ).item( 0 ) ).getAttribute( "action" ) );
    assertEquals( "Automatic", text( service, "startmode" ) );
  }

  @Test
  public void bothPackagesShipTheTokenCommentedOut() throws Exception {
    for ( String os : new String[] { "linux", "windows" } ) {
      String props = Files.readString( WORKER.resolve( os + "/worker.properties" ) );
      assertTrue( os, props.contains( "# tray.token =" ) );
      assertTrue( os, props.lines().noneMatch( l -> l.matches( "\\s*tray\\.token\\s*=.*" ) ) );
      assertTrue( os, props.lines().anyMatch( l -> l.matches( "tray\\.url\\s*=\\s*" ) ) );
    }
  }

  private static String text( Element e, String tag ) {
    return e.getElementsByTagName( tag ).item( 0 ).getTextContent().trim();
  }
}
