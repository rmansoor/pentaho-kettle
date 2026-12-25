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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.Result;
import org.pentaho.di.core.logging.KettleLogStore;
import org.pentaho.di.core.logging.KettleLoggingEvent;
import org.pentaho.di.core.logging.LogChannelInterface;
import org.pentaho.di.core.logging.LogLevel;
import org.pentaho.di.core.logging.LogMessage;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.JobEntryResult;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMetaDataCombi;

/** CWDI-437: a failed run says which step failed and its first error line, never a row. */
public class RunErrorsTest {

  @BeforeClass
  public static void logStore() {
    KettleLogStore.init();
  }

  private static void log( String channel, LogLevel level, String message ) {
    KettleLogStore.getAppender().addLogggingEvent(
      new KettleLoggingEvent( new LogMessage( message, channel, level ), System.currentTimeMillis(), level ) );
  }

  private static Trans failedTrans( String step, String channel ) {
    Trans trans = mock( Trans.class );
    when( trans.getErrors() ).thenReturn( 1 );
    StepInterface ok = mock( StepInterface.class );
    when( ok.getErrors() ).thenReturn( 0L );
    when( ok.getStepname() ).thenReturn( "Generate" );
    StepInterface bad = mock( StepInterface.class );
    when( bad.getErrors() ).thenReturn( 1L );
    when( bad.getStepname() ).thenReturn( step );
    LogChannelInterface log = mock( LogChannelInterface.class );
    when( log.getLogChannelId() ).thenReturn( channel );
    when( bad.getLogChannel() ).thenReturn( log );
    StepMetaDataCombi a = new StepMetaDataCombi();
    a.step = ok;
    StepMetaDataCombi b = new StepMetaDataCombi();
    b.step = bad;
    when( trans.getSteps() ).thenReturn( List.of( a, b ) );
    return trans;
  }

  @Test
  public void anAbortNamesItsStepAndMessageButNotTheRow() {
    String channel = UUID.randomUUID().toString();
    log( channel, LogLevel.BASIC, "Seen row nr 1 : [secret-value]" );
    log( channel, LogLevel.ERROR, "Row nr 1 causing abort \"Abort with error\": [4711], [Anna Smith]" );
    log( channel, LogLevel.ERROR, "stress: abort on purpose" );
    String error = RunErrors.of( failedTrans( "Stop here", channel ), true );
    assertEquals( "the step \"Stop here\" failed: stress: abort on purpose", error );
    assertFalse( error.contains( "Anna" ) );
  }

  @Test
  public void aDatabaseErrorSkipsItsHeadersAndStackFrames() {
    String channel = UUID.randomUUID().toString();
    log( channel, LogLevel.ERROR, "Unexpected error" );
    log( channel, LogLevel.ERROR, "org.pentaho.di.core.exception.KettleDatabaseException: \n"
      + "Error occurred while trying to connect to the database\n\nConnection refused\n"
      + "\tat org.pentaho.di.core.database.Database.normalConnect(Database.java:472)" );
    assertEquals( "the step \"Read orders\" failed: Error occurred while trying to connect to the database",
      RunErrors.of( failedTrans( "Read orders", channel ), true ) );
  }

  @Test
  public void aStepWithNoUsableLineIsNamedAlone() {
    String channel = UUID.randomUUID().toString();
    log( channel, LogLevel.ERROR, "Unexpected error:" );
    log( channel, LogLevel.ERROR, "Wrote row: [1], [2]" );
    assertEquals( "the step \"Sort\" failed; the worker's log says why", RunErrors.of( failedTrans( "Sort", channel ), true ) );
  }

  @Test
  public void aLongLineIsCut() {
    String channel = UUID.randomUUID().toString();
    log( channel, LogLevel.ERROR, "No space left on device " + "x".repeat( 400 ) );
    String error = RunErrors.of( failedTrans( "Sort rows", channel ), true );
    assertTrue( error, error.startsWith( "the step \"Sort rows\" failed: No space left on device" ) );
    assertTrue( error, error.endsWith( "…" ) );
    assertTrue( error.length() <= RunErrors.MAX_LINE + 60 );
  }

  @Test
  public void aRunWithoutErrorsHasNone() {
    Trans trans = mock( Trans.class );
    assertNull( RunErrors.of( trans, true ) );
  }

  @Test
  public void withoutAFailingStepTheCountStays() {
    Trans trans = mock( Trans.class );
    when( trans.getErrors() ).thenReturn( 2 );
    assertEquals( "2 errors", RunErrors.of( trans, false ) );
  }

  @Test
  public void aJobNamesItsFailedEntry() {
    String channel = UUID.randomUUID().toString();
    log( channel, LogLevel.ERROR, "The file /data/in.csv doesn't exist" );
    Job job = mock( Job.class );
    when( job.getErrors() ).thenReturn( 1 );
    Result passed = new Result();
    passed.setResult( true );
    Result failed = new Result();
    failed.setResult( false );
    failed.setNrErrors( 1 );
    JobEntryResult start = new JobEntryResult( passed, null, "", "", "Start", 0, null );
    JobEntryResult check = new JobEntryResult( failed, channel, "", "", "Check file", 1, null );
    when( job.getJobEntryResults() ).thenReturn( List.of( start, check ) );
    assertEquals( "the job entry \"Check file\" failed: The file /data/in.csv doesn't exist", RunErrors.of( job, true ) );
  }
}
