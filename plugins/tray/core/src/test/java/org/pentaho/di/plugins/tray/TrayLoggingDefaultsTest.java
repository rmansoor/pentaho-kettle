/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.junit.After;
import org.junit.Test;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleClientEnvironment;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.LogChannel;
import org.pentaho.di.core.logging.LoggingBuffer;

public class TrayLoggingDefaultsTest {

  @After
  public void clearLimits() {
    TrayLoggingDefaults.DEFAULTS.keySet().forEach( System::clearProperty );
    System.clearProperty( Const.KETTLE_PLUGIN_CLASSES );
    TrayLoggingDefaults.environment = System::getenv;
    TrayLoggingDefaults.reset();
  }

  /**
   * Through Kettle's real start-up: KettleClientEnvironment.init sizes the log buffer (Kettle's 5,000 lines) before any
   * lifecycle listener runs, so the hook must size it again. The line limit and the line timeout are read and set
   * together (KettleLogStore.init), so the 50,000 lines here also show the 240 minutes took effect.
   */
  @Test
  public void kettleEnvironmentInitLeavesTheBufferAtTheWorkersLimits() throws Exception {
    KettleEnvironment.reset();
    KettleClientEnvironment.reset();
    TrayLoggingDefaults.environment = () -> Map.of( "TRAY_ENABLED", "true" );
    System.setProperty( Const.KETTLE_PLUGIN_CLASSES, TrayLoggingDefaults.class.getName() );
    try {
      KettleEnvironment.init( false );
      assertEquals( "50000", System.getProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES ) );
      assertEquals( "240", System.getProperty( Const.KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES ) );
      LoggingBuffer buffer = KettleLogStore.getAppender();
      assertEquals( 50_000, buffer.getMaxNrLines() );
      assertEquals( 20_000, buffer.getMaxNrLinesPerRun() ); // CWDI-650
      LogChannel channel = new LogChannel( "CWDI-642 test" );
      for ( int i = 0; i < 20_000; i++ ) {
        channel.logBasic( "line " + i );
      }
      // Kettle's own 5,000-line cap would keep only 5,000
      assertTrue( "kept " + buffer.size(), buffer.size() >= 20_000 );
    } finally {
      KettleEnvironment.reset();
      KettleClientEnvironment.reset();
    }
  }

  @Test
  public void kettleEnvironmentInitLeavesKettlesOwnLimitsWhenSwitchedOff() throws Exception {
    KettleEnvironment.reset();
    KettleClientEnvironment.reset();
    TrayLoggingDefaults.environment = () -> Map.of( "TRAY_ENABLED", "true", "TRAY_LOGGING_DEFAULTS", "false" );
    System.setProperty( Const.KETTLE_PLUGIN_CLASSES, TrayLoggingDefaults.class.getName() );
    try {
      KettleEnvironment.init( false );
      assertEquals( null, System.getProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES ) );
      assertEquals( 5_000, KettleLogStore.getAppender().getMaxNrLines() );
    } finally {
      KettleEnvironment.reset();
      KettleClientEnvironment.reset();
    }
  }

  @Test
  public void appliesOnlyToTrayWorkers() {
    assertTrue( TrayLoggingDefaults.applies( Map.of( "TRAY_ENABLED", "true" ) ) );
    assertTrue( TrayLoggingDefaults.applies( Map.of( "TRAY_ENABLED", "Y" ) ) );
    assertTrue( TrayLoggingDefaults.applies( Map.of( "TRAY_URL", "https://tray:8570" ) ) );
    assertFalse( TrayLoggingDefaults.applies( Map.of() ) );
    assertFalse( TrayLoggingDefaults.applies( Map.of( "TRAY_ENABLED", "false", "TRAY_URL", "https://tray:8570" ) ) );
    assertFalse( TrayLoggingDefaults.applies( Map.of( "TRAY_ENABLED", "true", "TRAY_LOGGING_DEFAULTS", "false" ) ) );
  }

  @Test
  public void setsEveryLimitThatIsUnset() {
    Properties p = new Properties();
    List<String> report = TrayLoggingDefaults.apply( p );
    assertEquals( "4", p.getProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB ) );
    assertEquals( "50000", p.getProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES ) );
    assertEquals( "240", p.getProperty( Const.KETTLE_MAX_LOG_TIMEOUT_IN_MINUTES ) );
    assertEquals( "500", p.getProperty( Const.KETTLE_MAX_JOB_TRACKER_SIZE ) );
    assertEquals( "500", p.getProperty( Const.KETTLE_MAX_JOB_ENTRIES_LOGGED ) );
    assertEquals( "60", p.getProperty( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES ) );
    assertEquals( "Y", p.getProperty( Const.KETTLE_DISCARD_CHILD_LOG ) ); // CWDI-655
    assertEquals( "20000", p.getProperty( Const.KETTLE_MAX_LOG_LINES_PER_RUN ) ); // CWDI-650
    assertEquals( 8, report.size() );
    assertTrue( report.get( 0 ).endsWith( "(set here)" ) );
  }

  @Test
  public void theAdministratorsValueWins() {
    Properties p = new Properties();
    p.setProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES, "0" );
    p.setProperty( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES, " 1440 " );
    List<String> report = TrayLoggingDefaults.apply( p );
    assertEquals( "0", p.getProperty( Const.KETTLE_MAX_LOG_SIZE_IN_LINES ) );
    assertEquals( " 1440 ", p.getProperty( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES ) );
    assertTrue( report.contains( Const.KETTLE_MAX_LOG_SIZE_IN_LINES + "=0 (yours)" ) );
    assertTrue( report.contains( Const.KETTLE_CARTE_OBJECT_TIMEOUT_MINUTES + "=1440 (yours)" ) );
  }

  /**
   * The out-of-memory repro of the research (a job loop of 200 lines per pass): after every job entry, Job copies the
   * entry's new lines into the Result it passes on. Without a limit that text grows by ~23 K characters a pass, which
   * ran a 64 MB heap out of memory before 1,500 passes. With the worker's limit it stops at 4 MB / 4 characters.
   */
  @Test
  public void aJobLoopsResultLogTextStaysWithinTheWorkersLimit() {
    Properties limits = new Properties();
    TrayLoggingDefaults.apply( limits );
    System.setProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB, limits.getProperty( Const.KETTLE_MAX_LOG_BUFFER_SIZE_MB ) );
    StringBuilder pass = new StringBuilder();
    for ( int i = 0; i < 200; i++ ) {
      pass.append( "2026/12/31 12:00:00 - step 3.0 - Processed 10000 rows from SALES_FACT, batch 42, elapsed 1234 ms\n" );
    }
    String lines = pass.toString();
    Result passedOn = new Result();
    for ( int i = 0; i < 6_000; i++ ) {
      passedOn.appendLogText( lines );
      if ( i % 500 == 0 ) {
        assertTrue( "pass " + i, passedOn.getLogText().length() <= 4 * 1024 * 1024 / 4 );
      }
    }
    assertEquals( 4 * 1024 * 1024 / 4, passedOn.getLogText().length() );
  }
}
