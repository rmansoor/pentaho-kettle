// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 CrossWalk Data

package org.pentaho.di.www;

import java.io.IOException;
import java.io.PrintWriter;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.owasp.encoder.Encode;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.xml.XMLHandler;
import org.pentaho.di.i18n.BaseMessages;

/**
 * Stops this Carte server: {@code GET /kettle/stopCarte}. The answer is written first. The shutdown runs about a
 * second later on a separate daemon thread, so the client receives the answer before the web server goes down.
 * Parameters: {@code xml=Y} for an XML answer, {@code json=Y} for a JSON answer, HTML otherwise.
 */
public class StopCarteServlet extends BaseHttpServlet implements CartePluginInterface {
  private static final Class<?> PKG = StopCarteServlet.class; // for i18n purposes, needed by Translator2!!

  private static final long serialVersionUID = 4318297602115481021L;

  public static final String CONTEXT_PATH = "/kettle/stopCarte";
  public static final String REQUEST_ACCEPTED = "request_accepted";

  /** Delay in milliseconds between the answer and the shutdown. */
  static final long SHUTDOWN_DELAY = 1000L;

  /** Time in milliseconds the JVM gets to end by itself after the web server has stopped. */
  static final long EXIT_GRACE = 2000L;

  private final transient DelayedExecutor delayedExecutor;

  public StopCarteServlet() {
    this( new DelayedExecutor() );
  }

  public StopCarteServlet( DelayedExecutor delayedExecutor ) {
    this.delayedExecutor = delayedExecutor;
  }

  public String getService() {
    return CONTEXT_PATH + " (" + toString() + ")";
  }

  public void doGet( HttpServletRequest request, HttpServletResponse response ) throws IOException {
    if ( isJettyMode() && !request.getContextPath().startsWith( CONTEXT_PATH ) ) {
      return;
    }

    logBasic( BaseMessages.getString( PKG, "StopCarteServlet.shutdownRequest" ) );

    boolean useXML = "Y".equalsIgnoreCase( request.getParameter( "xml" ) );
    boolean useJson = "Y".equalsIgnoreCase( request.getParameter( "json" ) );
    String okMessage = BaseMessages.getString( PKG, "StopCarteServlet.shutdownRequest.status.ok" );

    response.setStatus( HttpServletResponse.SC_OK );

    if ( useJson ) {
      response.setContentType( "application/json" );
      response.setCharacterEncoding( Const.XML_ENCODING );
    } else if ( useXML ) {
      response.setContentType( "text/xml" );
      response.setCharacterEncoding( Const.XML_ENCODING );
    } else {
      response.setContentType( "text/html;charset=UTF-8" );
    }

    PrintWriter out = response.getWriter();
    if ( useJson ) {
      out.print( "{\"" + REQUEST_ACCEPTED + "\":true,\"message\":\"" + escapeJson( okMessage ) + "\"}" );
    } else if ( useXML ) {
      out.print( XMLHandler.getXMLHeader( Const.XML_ENCODING ) );
      out.print( new WebResult( WebResult.STRING_OK, okMessage ).getXML() );
    } else {
      String description = Encode.forHtml( toString() );
      out.println( "<HTML>" );
      out.println( "<HEAD><TITLE>" + description + "</TITLE>" );
      out.println( "<META http-equiv=\"Content-Type\" content=\"text/html; charset=UTF-8\">" );
      out.println( "</HEAD>" );
      out.println( "<BODY>" );
      out.println( "<H3>" + Encode.forHtml( BaseMessages.getString( PKG, "StopCarteServlet.status.label" ) )
        + ": " + Encode.forHtml( okMessage ) + "</H3>" );
      out.println( "</BODY>" );
      out.println( "</HTML>" );
    }
    out.flush();
    response.flushBuffer();

    delayedExecutor.execute( createStopTask(), SHUTDOWN_DELAY );
  }

  public String toString() {
    return BaseMessages.getString( PKG, "StopCarteServlet.description" );
  }

  public String getContextPath() {
    return CONTEXT_PATH;
  }

  /** The task that stops the web server. */
  Runnable createStopTask() {
    return new Runnable() {
      public void run() {
        Carte carte = CarteSingleton.getCarte();
        WebServer webServer = carte == null ? null : carte.getWebServer();
        if ( webServer == null ) {
          logError( "Unable to stop Carte: no Carte instance or web server is running in this JVM." );
          return;
        }
        webServer.stopServer();
        // Carte's main thread returns from join() and the JVM normally ends. This thread is a daemon thread, so it
        // does not keep the JVM alive. If the JVM is still here after the grace time, for example because of
        // non-daemon threads, end it.
        try {
          Thread.sleep( EXIT_GRACE );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
        }
        exit( 0 );
      }
    };
  }

  /** Ends the JVM. Separate method so tests can override it. */
  void exit( int status ) {
    System.exit( status );
  }

  private static String escapeJson( String s ) {
    StringBuilder sb = new StringBuilder();
    for ( char c : s.toCharArray() ) {
      switch ( c ) {
        case '"':
          sb.append( "\\\"" );
          break;
        case '\\':
          sb.append( "\\\\" );
          break;
        case '\n':
          sb.append( "\\n" );
          break;
        case '\r':
          sb.append( "\\r" );
          break;
        case '\t':
          sb.append( "\\t" );
          break;
        default:
          if ( c < 0x20 ) {
            sb.append( String.format( "\\u%04x", (int) c ) );
          } else {
            sb.append( c );
          }
      }
    }
    return sb.toString();
  }

  /** Runs a task once on a new daemon thread after a delay. */
  public static class DelayedExecutor {
    public DelayedExecutor() {
    }

    public void execute( final Runnable runnable, final long delay ) {
      Thread thread = new Thread( new Runnable() {
        public void run() {
          try {
            Thread.sleep( delay );
          } catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            return;
          }
          runnable.run();
        }
      }, "StopCarteServlet-delayed-stop" );
      thread.setDaemon( true );
      thread.start();
    }
  }
}
