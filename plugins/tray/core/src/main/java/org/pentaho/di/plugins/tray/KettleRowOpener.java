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

import com.crosswalkdata.helix.tray.scan.ScanSpec;
import com.crosswalkdata.helix.tray.scan.ScanValues;
import com.crosswalkdata.helix.tray.scan.SourcePushDown;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleStepException;
import org.pentaho.di.core.exception.KettleValueException;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.LoggingRegistry;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.row.ValueMetaInterface;
import org.pentaho.di.core.row.value.ValueMetaTimestamp;
import org.pentaho.di.repository.Repository;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.TransAdapter;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.RowAdapter;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.www.SlaveServerConfig;

/**
 * Runs a transformation for {@code trayRows} (CWDI-332) and feeds one step's rows in, each written as a JSON array.
 * It loads the transformation with {@link KettleRunStarter#loadTrans}, the code a Tray run uses, so the same paths,
 * repository rules, parameters and variables apply. The run isn't put in Carte's list of runs: it isn't a run Tray
 * tracks, and its rows go to the caller only.
 */
class KettleRowOpener implements TrayRowsServlet.Opener {

  private static final ObjectMapper JSON = new ObjectMapper();

  private final SlaveServerConfig config;
  /** Where a scan run's package comes from (CWDI-513); replaced in tests. */
  private final KettleRunStarter.PackageSource packages;

  KettleRowOpener( SlaveServerConfig config ) {
    this( config, KettleRunStarter.livePackages() );
  }

  KettleRowOpener( SlaveServerConfig config, KettleRunStarter.PackageSource packages ) {
    this.config = config;
    this.packages = packages;
  }

  @Override
  public TrayRowsServlet.Reading open( TrayRunRequest r, String step, RowFeed feed )
    throws TrayRunServlet.NotFoundException, KettleException {
    return open( r, step, feed, null );
  }

  /**
   * With a scan (CWDI-492): only the steps that feed the service step run, the push-down is applied to the source
   * when the pipeline is the version the service pins, and the rows go into the feed as values of the declared
   * column types.
   */
  @Override
  public TrayRowsServlet.Reading open( TrayRunRequest r, String step, RowFeed feed, ScanSpec scan )
    throws TrayRunServlet.NotFoundException, KettleException {
    if ( r.isServerRun() && scan == null ) {
      throw new KettleException( "a run of the Pentaho Server is read here only as a data service scan" );
    }
    ServerRun server = null;
    boolean opened = false;
    try {
      Repository repository;
      TransMeta meta;
      if ( r.isServerRun() ) {
        // CWDI-513: the pipeline comes from the server, claimed and sealed for this worker, as for any of its runs.
        KettleRunStarter.ServerTrans st = KettleRunStarter.serverTrans( r, packages );
        server = st.run();
        repository = server.repository;
        meta = st.meta();
      } else {
        repository = r.repository ? KettleRunStarter.repository( config, r ) : null;
        String revision = scan != null && repository != null ? KettleRunStarter.pinnedRevision( scan.version ) : null;
        // CWDI-510: a scan of a repository pipeline runs the revision the service pins, not the current one
        meta = revision != null ? KettleRunStarter.loadTransAt( r, repository, revision )
          : KettleRunStarter.loadTrans( r, repository );
      }
      TrayRowsServlet.Reading reading = open( r, step, feed, scan, server, repository, meta );
      opened = true;
      return reading;
    } finally {
      if ( !opened && server != null ) {
        server.ended();
      }
    }
  }

  private TrayRowsServlet.Reading open( TrayRunRequest r, String step, RowFeed feed, ScanSpec scan, ServerRun server,
                                        Repository repository, TransMeta meta )
    throws TrayRunServlet.NotFoundException, KettleException {
    if ( meta.findStep( step ) == null ) {
      throw new TrayRunServlet.NotFoundException( "no step '" + step + "' in transformation " + meta.getName() );
    }
    SourcePushDown.Outcome pushDown = null;
    ScanValues values = null;
    if ( scan != null ) {
      String version;
      if ( server != null ) {
        // The server sealed the version the service pins into the package itself, and named it in the scan.
        version = scan.version;
      } else {
        try {
          version = SourcePushDown.version( meta, r.repository );
        } catch ( java.io.IOException e ) {
          version = null;
        }
      }
      KettleRunStarter.upstreamOnly( meta, step ); // nothing after the service step runs: no writes
      pushDown = SourcePushDown.apply( meta, scan, version );
      List<String> missing = ScanValues.missing( scan.columns, meta.getStepFields( step ) );
      if ( !missing.isEmpty() ) {
        throw new KettleException( "the service step '" + step + "' has no field " + String.join( ", ", missing )
          + "; the service may need publishing again" );
      }
      values = new ScanValues( scan.columns, java.time.ZoneId.systemDefault() );
    }
    meta.setVariable( CarteRunSource.TRAY_JOB_ID_VARIABLE, r.trayJobId );
    List<Map<String, Object>> fields = fields( meta.getStepFields( step ) );
    ScanValues converter = values;
    SourcePushDown.Outcome outcome = pushDown;

    LogLevel logLevel = r.logLevel == null ? LogLevel.BASIC : LogLevel.getLogLevelForCode( r.logLevel );
    SimpleLoggingObject logObject =
      new SimpleLoggingObject( TrayRowsServlet.CONTEXT_PATH, LoggingObjectType.CARTE, null );
    logObject.setContainerObjectId( r.trayJobId );
    logObject.setLogLevel( logLevel );
    Trans trans = new Trans( meta, logObject );
    trans.setRepository( repository );
    trans.setLogLevel( logLevel );
    trans.prepareExecution( null );
    List<StepInterface> copies = trans.findStepInterfaces( step );
    RowAdapter listener = new RowAdapter() {
      @Override
      public void rowWrittenEvent( RowMetaInterface rowMeta, Object[] row ) throws KettleStepException {
        if ( feed.isClosed() ) {
          return;
        }
        try {
          if ( converter != null ) {
            feed.put( converter.convert( rowMeta, row ) );
          } else {
            feed.put( json( rowMeta, row ) );
          }
        } catch ( KettleValueException | JsonProcessingException e ) {
          throw new KettleStepException( "Tray rows: a value of step '" + step + "' can't be sent", e );
        }
      }
    };
    for ( StepInterface copy : copies ) {
      copy.addRowListener( listener );
    }
    trans.addTransListener( new TransAdapter() {
      @Override
      public void transFinished( Trans t ) {
        // CWDI-509: Kettle stops the whole transformation when a step fails, so "stopped" doesn't mean "stopped on
        // purpose". Errors always fail the read, scan or not. When the servlet stops it (a limit, the caller gone),
        // the feed is already closed and this end goes nowhere; any other stop (the memory guard, an administrator)
        // cut the rows short, which a read must never pass off as all of them.
        feed.end( endError( t ) );
      }
    } );
    return new TrayRowsServlet.Reading() {
      private boolean started;

      @Override
      public List<Map<String, Object>> fields() {
        return fields;
      }

      @Override
      public SourcePushDown.Outcome pushDown() {
        return outcome;
      }

      @Override
      public void start() throws KettleException {
        started = true;
        trans.startThreads();
        if ( server != null ) {
          server.started( trans::stopAll ); // the server's time limit for the run
        }
      }

      @Override
      public void stop() {
        try {
          if ( started ) {
            if ( !trans.isFinishedOrStopped() ) {
              trans.stopAll();
            }
            trans.waitUntilFinished();
          }
        } finally {
          String channel = trans.getLogChannelId();
          KettleLogStore.discardLines( channel, true );
          LoggingRegistry.getInstance().removeIncludingChildren( channel );
          if ( server != null ) {
            server.ended(); // its temporary files go; its passwords stay hidden a while for late log lines
          }
        }
      }
    };
  }

  /**
   * Why a read of rows ended early, or null when the transformation ran to its end: the failed step and the first
   * error line it logged (as Tray shows for a failed run, CWDI-437), with any password of the run masked.
   */
  static String endError( Trans t ) {
    if ( t.getErrors() > 0 ) {
      String why = RunErrors.of( t, false );
      return "the transformation failed: " + RunMasks.mask( why == null ? RunErrors.count( t.getErrors() ) : why );
    }
    return t.isStopped() ? "the transformation was stopped on the worker before its end" : null;
  }

  static List<Map<String, Object>> fields( RowMetaInterface rowMeta ) {
    List<Map<String, Object>> fields = new ArrayList<>();
    for ( ValueMetaInterface v : rowMeta.getValueMetaList() ) {
      Map<String, Object> f = new LinkedHashMap<>();
      f.put( "name", v.getName() );
      f.put( "type", v.getTypeDesc() );
      f.put( "length", v.getLength() );
      f.put( "precision", v.getPrecision() );
      fields.add( f );
    }
    return fields;
  }

  /**
   * One row as a JSON array. Integers, numbers and big numbers are JSON numbers (a number that isn't finite is a
   * string), dates and timestamps ISO-8601 instants, binary Base64, anything else its text.
   */
  static String json( RowMetaInterface rowMeta, Object[] row ) throws KettleValueException, JsonProcessingException {
    return json( rowMeta, row, null );
  }

  /**
   * As {@link #json(RowMetaInterface, Object[])}, for a preview of a server run (CWDI-329): {@code mask} is applied to
   * every text value, and a binary value is null, since a password in it couldn't be masked.
   */
  static String json( RowMetaInterface rowMeta, Object[] row, java.util.function.UnaryOperator<String> mask )
    throws KettleValueException, JsonProcessingException {
    int n = rowMeta.size();
    List<Object> values = new ArrayList<>( n );
    for ( int i = 0; i < n; i++ ) {
      ValueMetaInterface v = rowMeta.getValueMeta( i );
      Object data = row == null || i >= row.length ? null : row[ i ];
      Object value = v.isNull( data ) || mask != null && v.getType() == ValueMetaInterface.TYPE_BINARY ? null : value( v, data );
      values.add( mask != null && value instanceof String text ? mask.apply( text ) : value );
    }
    return JSON.writeValueAsString( values );
  }

  private static Object value( ValueMetaInterface v, Object data ) throws KettleValueException {
    switch ( v.getType() ) {
      case ValueMetaInterface.TYPE_INTEGER:
        return v.getInteger( data );
      case ValueMetaInterface.TYPE_NUMBER:
        Double d = v.getNumber( data );
        return d == null || d.isNaN() || d.isInfinite() ? String.valueOf( d ) : d;
      case ValueMetaInterface.TYPE_BIGNUMBER:
        return v.getBigNumber( data );
      case ValueMetaInterface.TYPE_BOOLEAN:
        return v.getBoolean( data );
      case ValueMetaInterface.TYPE_TIMESTAMP:
        Timestamp t = v instanceof ValueMetaTimestamp ts ? ts.getTimestamp( data ) : null;
        if ( t != null ) {
          return t.toInstant().toString();
        }
        Date td = v.getDate( data );
        return td == null ? null : td.toInstant().toString();
      case ValueMetaInterface.TYPE_DATE:
        Date date = v.getDate( data );
        return date == null ? null : date.toInstant().toString();
      case ValueMetaInterface.TYPE_BINARY:
        byte[] b = v.getBinary( data );
        return b == null ? null : Base64.getEncoder().encodeToString( b );
      default:
        return v.getString( data );
    }
  }
}
