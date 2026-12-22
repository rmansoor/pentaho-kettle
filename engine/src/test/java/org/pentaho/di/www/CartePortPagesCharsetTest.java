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

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** CWDI-343: the port pages say they are UTF-8 and are written in it, so a name such as "Größe" reads right. */
public class CartePortPagesCharsetTest {
  private static final String NAME = "Größe";

  private final ByteArrayOutputStream body = new ByteArrayOutputStream();
  private final Map<String, String> query = new HashMap<>();
  private TransformationMap map;
  private HttpServletRequest request;
  private HttpServletResponse response;

  @Before
  public void setUp() throws Exception {
    map = mock( TransformationMap.class );
    request = mock( HttpServletRequest.class );
    response = mock( HttpServletResponse.class );
    when( request.getParameter( anyString() ) ).thenAnswer( call -> query.get( call.<String>getArgument( 0 ) ) );
    when( response.getOutputStream() ).thenReturn( new ServletOutputStream() {
      @Override
      public boolean isReady() {
        return true;
      }

      @Override
      public void setWriteListener( WriteListener listener ) {
        // Written at once: nothing to listen for.
      }

      @Override
      public void write( int b ) {
        body.write( b );
      }
    } );

    SocketPortAllocation port = mock( SocketPortAllocation.class );
    when( port.getPort() ).thenReturn( 40001 );
    when( port.isAllocated() ).thenReturn( true );
    when( port.getTransformationName() ).thenReturn( NAME );
    when( map.allocateServerSocketPort( anyInt(), anyString(), anyString(), anyString(), anyString(), anyString(),
      anyString(), anyString(), anyString(), anyString() ) ).thenReturn( port );
    when( map.getHostServerSocketPorts( anyString() ) ).thenReturn( List.of( port ) );

    query.put( AllocateServerSocketServlet.PARAM_RANGE_START, "40000" );
    query.put( AllocateServerSocketServlet.PARAM_HOSTNAME, NAME );
    query.put( AllocateServerSocketServlet.PARAM_ID, "run-1" );
    query.put( AllocateServerSocketServlet.PARAM_TRANSFORMATION_NAME, NAME );
    query.put( AllocateServerSocketServlet.PARAM_SOURCE_SLAVE, "a" );
    query.put( AllocateServerSocketServlet.PARAM_SOURCE_STEPNAME, NAME );
    query.put( AllocateServerSocketServlet.PARAM_SOURCE_STEPCOPY, "0" );
    query.put( AllocateServerSocketServlet.PARAM_TARGET_SLAVE, "b" );
    query.put( AllocateServerSocketServlet.PARAM_TARGET_STEPNAME, NAME );
    query.put( AllocateServerSocketServlet.PARAM_TARGET_STEPCOPY, "0" );
  }

  private String text() {
    return body.toString( StandardCharsets.UTF_8 );
  }

  @Test
  public void allocateSocketSaysUtf8AndWritesIt() throws Exception {
    when( request.getContextPath() ).thenReturn( AllocateServerSocketServlet.CONTEXT_PATH );
    new AllocateServerSocketServlet( map ).doGet( request, response );

    verify( response ).setContentType( "text/html;charset=UTF-8" );
    assertTrue( text(), text().contains( "Transformation name : " + NAME + "<br>" ) );
    assertEquals( text().getBytes( StandardCharsets.UTF_8 ).length, body.size() );
  }

  @Test
  public void allocateSocketXmlIsUnchanged() throws Exception {
    query.put( "xml", "Y" );
    when( request.getContextPath() ).thenReturn( AllocateServerSocketServlet.CONTEXT_PATH );
    new AllocateServerSocketServlet( map ).doGet( request, response );

    verify( response ).setContentType( "text/xml" );
    verify( response ).setCharacterEncoding( "UTF-8" );
    verify( response, never() ).setContentType( "text/html;charset=UTF-8" );
    assertTrue( text(), text().contains( "<port>40001</port>" ) );
  }

  @Test
  public void listSocketSaysUtf8AndWritesIt() throws Exception {
    query.put( ListServerSocketServlet.PARAM_HOSTNAME, NAME );
    when( request.getContextPath() ).thenReturn( ListServerSocketServlet.CONTEXT_PATH );
    new ListServerSocketServlet( map ).doGet( request, response );

    verify( response ).setContentType( "text/html;charset=UTF-8" );
    assertTrue( text(), text().contains( "<H1>Ports for host &#39;" + NAME + "&#39;</H1>" ) );
    assertTrue( text(), text().contains( "Transformation=" + NAME + "," ) );
    assertEquals( text().getBytes( StandardCharsets.UTF_8 ).length, body.size() );
  }
}
