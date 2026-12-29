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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;

/** CWDI-459: a soft restart stops the runs, clears what they left, and registers again as a new process. */
public class WorkerRestartTest {

  private static final Instant NOW = Instant.parse( "2026-12-25T20:00:00Z" );

  private final List<String> did = new ArrayList<>();
  private final Set<String> active = new LinkedHashSet<>( List.of( "t-1", "j-1" ) );
  private final Set<String> stubborn = new LinkedHashSet<>();
  private Instant startedAt;
  private Map<String, Object> note;
  private boolean gateOpenWhileStopping = true;

  private final WorkerRestart.Engine engine = new WorkerRestart.Engine() {
    @Override public List<String> activeRuns() {
      return new ArrayList<>( active );
    }

    @Override public void pauseRegistration() {
      did.add( "pause registration" );
    }

    @Override public void stopAll() {
      did.add( "stop all" );
      gateOpenWhileStopping = RunGate.enter();
      active.retainAll( stubborn );
    }

    @Override public void dropEnded() {
      did.add( "drop ended" );
    }

    @Override public void resetGuard() {
      did.add( "reset guard" );
    }

    @Override public void reRegister( Instant at, Map<String, Object> restart ) {
      did.add( "register" );
      startedAt = at;
      note = restart;
    }
  };

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  @Before
  @After
  public void clean() {
    RunGate.reset();
    CarteRunSource.unhideAll();
  }

  private WorkerRestart restart() {
    return new WorkerRestart( engine, new LogChannel( "test" ), 200, 10, () -> NOW );
  }

  @Test
  public void stopsTheRunsClearsUpAndRegistersAsANewProcess() {
    WorkerRestart r = restart();
    assertEquals( Integer.valueOf( 2 ), r.start( "admin", Runnable::run ) );
    assertEquals( List.of( "pause registration", "stop all", "drop ended", "reset guard", "register" ), did );
    assertFalse( "no new run starts during the restart", gateOpenWhileStopping );
    assertTrue( "runs start again afterwards", RunGate.enter() );
    RunGate.leave();
    assertEquals( NOW, startedAt );
    assertEquals( "admin", note.get( "requestedBy" ) );
    assertEquals( NOW.toString(), note.get( "at" ) );
    assertEquals( 0, note.get( "runsNotStopped" ) );
    assertFalse( r.isRestarting() );
  }

  @Test
  public void aRunThatWontStopIsNamedInTheRegistrationAndNoLongerReported() {
    stubborn.add( "t-1" );
    restart().start( "admin", Runnable::run );
    assertEquals( 1, note.get( "runsNotStopped" ) );
    assertEquals( "1 run didn't stop; restart the worker's process", note.get( "message" ) );
    assertTrue( CarteRunSource.isHidden( "t-1" ) );
    assertFalse( CarteRunSource.isHidden( "j-1" ) );
  }

  @Test
  public void onlyOneRestartAtATime() {
    WorkerRestart r = restart();
    List<Runnable> later = new ArrayList<>();
    assertEquals( Integer.valueOf( 2 ), r.start( "admin", later::add ) );
    assertTrue( r.isRestarting() );
    assertNull( r.start( "other", Runnable::run ) );
    later.get( 0 ).run();
    assertFalse( r.isRestarting() );
    assertEquals( "admin", note.get( "requestedBy" ) );
  }

  @Test
  public void aFailureHalfWayStillRegistersAgainAndSaysSo() {
    WorkerRestart.Engine failing = new WorkerRestart.Engine() {
      @Override public List<String> activeRuns() {
        return List.of();
      }
      @Override public void pauseRegistration() {
      }
      @Override public void stopAll() {
        throw new IllegalStateException( "boom" );
      }
      @Override public void dropEnded() {
      }
      @Override public void resetGuard() {
      }
      @Override public void reRegister( Instant at, Map<String, Object> restart ) {
        note = restart;
      }
    };
    new WorkerRestart( failing, new LogChannel( "test" ), 200, 10, () -> NOW ).start( "admin", Runnable::run );
    assertEquals( "the restart failed half way: java.lang.IllegalStateException: boom", note.get( "message" ) );
    assertTrue( RunGate.enter() );
    RunGate.leave();
  }
}
