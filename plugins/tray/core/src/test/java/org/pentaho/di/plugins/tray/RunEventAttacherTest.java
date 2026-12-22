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

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LoggingObjectType;
import org.pentaho.di.core.logging.SimpleLoggingObject;
import org.pentaho.di.core.util.HttpClientManager;

/** The log lines {@link RunEventAttacher} sends for a run (CWDI-209): the run's own, never rows. */
public class RunEventAttacherTest {

  /** A pusher that keeps what it is given instead of sending it. */
  static final class Recorder extends RunEventPusher {
    final List<Map<String, Object>> logs = new CopyOnWriteArrayList<>();

    Recorder() {
      super( "http://127.0.0.1:1", "token-0123456789abcdef", "6f1c2d7e-0001-4a1b-8c2d-000000000209", "w1", "carte-1",
        () -> null, TrayCallGuard.SYSTEM_CLOCK, new LogChannel( "test" ), HttpClientManager.getInstance().createBuilder().build(),
        Executors.newSingleThreadScheduledExecutor() );
    }

    @Override
    public void enqueue( String kind, Map<String, Object> source, Map<String, Object> data ) {
      if ( "log".equals( kind ) ) {
        logs.add( data );
      }
    }
  }

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  private RunEventAttacher.LogRelay relay;

  @After
  public void stopRelay() {
    if ( relay != null ) {
      relay.stop();
    }
  }

  @Test
  public void theRunsOwnLogLinesAndItsStepsAreSentAndNoOneElses() {
    LogChannel runLog = new LogChannel( "load_dw" );
    SimpleLoggingObject run = new SimpleLoggingObject( "load_dw", LoggingObjectType.TRANS, null );
    run.setLogChannelId( runLog.getLogChannelId() );
    // As a step registers: its subject is the step itself, whose parent is the transformation.
    LogChannel stepLog = new LogChannel( new SimpleLoggingObject( "Table output", LoggingObjectType.STEP, run ) );
    LogChannel otherRun = new LogChannel( "someone_elses_run" );

    Recorder pusher = new Recorder();
    relay = RunEventAttacher.LogRelay.start( runLog.getLogChannelId(), pusher );
    runLog.logBasic( "Starting the transformation" );
    stepLog.logError( "Couldn't open the connection" );
    otherRun.logBasic( "not this run's" );

    assertEquals( List.of( "Starting the transformation", "Couldn't open the connection" ), messages( pusher ) );
    Map<String, Object> error = pusher.logs.get( 1 );
    assertEquals( LogLevel.ERROR.getDescription(), error.get( "level" ) );
    assertEquals( true, error.get( "error" ) );
  }

  @Test
  public void rowlevelLinesWhichHoldRowContentsAreNotSent() {
    LogChannel runLog = new LogChannel( "load_dw" );
    runLog.setLogLevel( LogLevel.ROWLEVEL );
    Recorder pusher = new Recorder();
    relay = RunEventAttacher.LogRelay.start( runLog.getLogChannelId(), pusher );

    runLog.logRowlevel( "Read row: [42, alice@example.com]" );
    runLog.logDebug( "Debug line" );

    assertEquals( List.of( "Debug line" ), messages( pusher ) );
  }

  @Test
  public void longLinesAreCutAndNothingIsSentAfterTheRelayStops() {
    LogChannel runLog = new LogChannel( "load_dw" );
    Recorder pusher = new Recorder();
    relay = RunEventAttacher.LogRelay.start( runLog.getLogChannelId(), pusher );

    runLog.logBasic( "x".repeat( RunEventAttacher.MAX_MESSAGE + 100 ) );
    relay.stop();
    runLog.logBasic( "after the run" );

    assertEquals( 1, pusher.logs.size() );
    String m = (String) pusher.logs.get( 0 ).get( "message" );
    assertTrue( m.length() <= RunEventAttacher.MAX_MESSAGE + 1 );
  }

  private static List<String> messages( Recorder pusher ) {
    return pusher.logs.stream().map( d -> (String) d.get( "message" ) ).collect( Collectors.toList() );
  }
}
