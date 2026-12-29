/*! ******************************************************************************
 *
 * Pentaho Data Integration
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

package org.pentaho.di.www;

import org.junit.Before;
import org.junit.Test;

import javax.servlet.ServletOutputStream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** CWDI-343: Carte's port pages say they are UTF-8 and are written in UTF-8, so a name like "Größe" reads right. */
public class CartePortPagesCharsetTest {
  private static final String NAME = "Größe";

  private TransformationMap transformations;
  private HttpServletRequest request;
  private HttpServletResponse response;
  private final ByteArrayOutputStream body = new ByteArrayOutputStream();
  private final Map<String, String> parameters = new HashMap<>();

  @Before
  public void setUp() throws Exception {
    transformations = mock( TransformationMap.class );
    request = mock( HttpServletRequest.class );
    response = mock( HttpServletResponse.class );
    when( request.getParameter( anyString() ) ).thenAnswer( i -> parameters.get( (String) i.getArgument( 0 ) ) );
    when( response.getOutputStream() ).thenReturn( new ServletOutputStream() {
      @Override
      public void write( int b ) {
        body.write( b );
      }
    } );

    SocketPortAllocation allocation = mock( SocketPortAllocation.class );
    when( allocation.getPort() ).thenReturn( 40001 );
    when( allocation.isAllocated() ).thenReturn( true );
    when( allocation.getTransformationName() ).thenReturn( NAME );
    when( allocation.getSourceStepName() ).thenReturn( NAME );
    when( transformations.allocateServerSocketPort( anyInt(), anyString(), anyString(), anyString(), anyString(),
      anyString(), anyString(), anyString(), anyString(), anyString() ) ).thenReturn( allocation );
    when( transformations.getHostServerSocketPorts( anyString() ) ).thenReturn( Collections.singletonList( allocation ) );

    parameters.put( AllocateServerSocketServlet.PARAM_RANGE_START, "40000" );
    parameters.put( AllocateServerSocketServlet.PARAM_HOSTNAME, NAME );
    parameters.put( AllocateServerSocketServlet.PARAM_ID, "run-1" );
    parameters.put( AllocateServerSocketServlet.PARAM_TRANSFORMATION_NAME, NAME );
    parameters.put( AllocateServerSocketServlet.PARAM_SOURCE_SLAVE, "a" );
    parameters.put( AllocateServerSocketServlet.PARAM_SOURCE_STEPNAME, NAME );
    parameters.put( AllocateServerSocketServlet.PARAM_SOURCE_STEPCOPY, "0" );
    parameters.put( AllocateServerSocketServlet.PARAM_TARGET_SLAVE, "b" );
    parameters.put( AllocateServerSocketServlet.PARAM_TARGET_STEPNAME, NAME );
    parameters.put( AllocateServerSocketServlet.PARAM_TARGET_STEPCOPY, "0" );
  }

  private String utf8() {
    return new String( body.toByteArray(), StandardCharsets.UTF_8 );
  }

  @Test
  public void theAllocationPageNamesAndUsesUtf8() throws Exception {
    when( request.getContextPath() ).thenReturn( AllocateServerSocketServlet.CONTEXT_PATH );
    new AllocateServerSocketServlet( transformations ).doGet( request, response );

    verify( response ).setContentType( "text/html;charset=UTF-8" );
    assertTrue( utf8(), utf8().contains( "Transformation name : " + NAME + "<br>" ) );
  }

  @Test
  public void theAllocationXmlStaysAsItWas() throws Exception {
    parameters.put( "xml", "Y" );
    when( request.getContextPath() ).thenReturn( AllocateServerSocketServlet.CONTEXT_PATH );
    new AllocateServerSocketServlet( transformations ).doGet( request, response );

    verify( response ).setContentType( "text/xml" );
    verify( response ).setCharacterEncoding( "UTF-8" );
    verify( response, never() ).setContentType( "text/html;charset=UTF-8" );
    assertTrue( utf8(), utf8().contains( "<port>40001</port>" ) );
  }

  @Test
  public void theListPageNamesAndUsesUtf8() throws Exception {
    parameters.put( ListServerSocketServlet.PARAM_HOSTNAME, NAME );
    when( request.getContextPath() ).thenReturn( ListServerSocketServlet.CONTEXT_PATH );
    new ListServerSocketServlet( transformations ).doGet( request, response );

    verify( response ).setContentType( "text/html;charset=UTF-8" );
    String page = utf8();
    assertTrue( page, page.contains( "<H1>Ports for host &#39;" + NAME + "&#39;</H1>" ) );
    assertTrue( page, page.contains( "Transformation=" + NAME + "," ) );
    // Every byte of the page is UTF-8: "ö" and "ß" are two bytes each.
    assertEquals( page.getBytes( StandardCharsets.UTF_8 ).length, body.size() );
  }
}
