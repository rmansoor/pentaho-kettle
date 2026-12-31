/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.core.logging;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

/** CWDI-643: logging memory that stayed reachable after the thing it belonged to had ended. */
public class LoggingLeaksTest {

  @BeforeClass
  public static void initLogStore() {
    if ( !KettleLogStore.isInitialized() ) {
      KettleLogStore.init();
    }
  }

  @Before
  @After
  public void resetRegistry() {
    LoggingRegistry.getInstance().reset();
  }

  /** A long-lived parent (an Executor step, a looping job) that discards each child it ran. */
  @Test
  public void discardingChildrenLeavesTheParentsChildListEmpty() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String parentId = registry.registerLoggingSource( new SimpleLoggingObject( "loop", LoggingObjectType.JOB, null ) );
    LoggingObjectInterface parent = registry.getLoggingObject( parentId );
    for ( int i = 0; i < 10_000; i++ ) {
      SimpleLoggingObject child = new SimpleLoggingObject( "pass " + i, LoggingObjectType.TRANS, parent );
      String childId = registry.registerLoggingSource( child );
      registry.registerLoggingSource( new SimpleLoggingObject( "step", LoggingObjectType.STEP, registry.getLoggingObject( childId ) ) );
      assertEquals( 3, registry.getLogChannelChildren( parentId ).size() ); // the parent, the pass and its step
      registry.removeIncludingChildren( childId );
    }
    List<String> left = registry.getLogChannelChildren( parentId );
    assertEquals( List.of( parentId ), left );
    assertEquals( 1, registry.getMap().size() );
  }

  @Test
  public void discardingAChildWhoseEntryIsGoneStillLeavesNoTrace() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String parentId = registry.registerLoggingSource( new SimpleLoggingObject( "loop", LoggingObjectType.JOB, null ) );
    LoggingObjectInterface parent = registry.getLoggingObject( parentId );
    String childId = registry.registerLoggingSource( new SimpleLoggingObject( "pass", LoggingObjectType.TRANS, parent ) );
    assertEquals( 2, registry.getLogChannelChildren( parentId ).size() );
    registry.getMap().remove( childId ); // purged already
    registry.removeIncludingChildren( childId );
    assertEquals( List.of( parentId ), registry.getLogChannelChildren( parentId ) );
  }

  /**
   * The StaleWriter repro of the research: a channel keeps the file-writer buffer it found first. Once that writer
   * stopped (or its thread ended on an I/O error), 100,000 more lines piled up in a buffer nobody wrote out (+17 MB).
   */
  @Test
  public void linesAfterTheWriterStoppedDontPileUp() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String jobId = registry.registerLoggingSource( new SimpleLoggingObject( "job", LoggingObjectType.JOB, null ) );
    LoggingObjectInterface job = registry.getLoggingObject( jobId );
    LogChannelFileWriterBuffer writer = new LogChannelFileWriterBuffer( jobId );
    registry.registerLogChannelFileWriterBuffer( writer );

    LogChannel channel = new LogChannel( new SimpleLoggingObject( "entry", LoggingObjectType.JOBENTRY, job ) );
    channel.logBasic( "while the writer runs" );
    assertEquals( 1, writer.size() );
    assertTrue( registry.isLogChannelFileWriterBufferActive( writer ) );

    registry.removeLogChannelFileWriterBuffer( jobId ); // what LogChannelFileWriter.stopLogging does
    assertFalse( registry.isLogChannelFileWriterBufferActive( writer ) );
    for ( int i = 0; i < 100_000; i++ ) {
      channel.logBasic( "after the writer stopped " + i );
    }
    assertEquals( 1, writer.size() );
  }

  @Test
  public void aNewWriterOnTheSameChannelGetsTheLines() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String jobId = registry.registerLoggingSource( new SimpleLoggingObject( "job", LoggingObjectType.JOB, null ) );
    LoggingObjectInterface job = registry.getLoggingObject( jobId );
    LogChannelFileWriterBuffer first = new LogChannelFileWriterBuffer( jobId );
    registry.registerLogChannelFileWriterBuffer( first );
    LogChannel channel = new LogChannel( new SimpleLoggingObject( "entry", LoggingObjectType.JOBENTRY, job ) );
    channel.logBasic( "one" );
    registry.removeLogChannelFileWriterBuffer( jobId );

    LogChannelFileWriterBuffer second = new LogChannelFileWriterBuffer( jobId );
    registry.registerLogChannelFileWriterBuffer( second );
    channel.logBasic( "two" );
    assertEquals( 1, first.size() );
    assertEquals( 1, second.size() );
    assertSame( second, registry.getLogChannelFileWriterBuffer( channel.getLogChannelId() ) );
  }

  /** The purge shield covers only writers still running: a stopped writer's channels can be purged again. */
  @Test
  public void aStoppedWritersChannelsAreNoLongerShieldedFromThePurge() {
    LoggingRegistry registry = LoggingRegistry.getInstance();
    String jobId = registry.registerLoggingSource( new SimpleLoggingObject( "job", LoggingObjectType.JOB, null ) );
    LoggingObjectInterface job = registry.getLoggingObject( jobId );
    String entryId = registry.registerLoggingSource( new SimpleLoggingObject( "entry", LoggingObjectType.JOBENTRY, job ) );
    registry.registerLogChannelFileWriterBuffer( new LogChannelFileWriterBuffer( jobId ) );
    assertTrue( registry.getLogChannelFileWriterBufferIds().contains( entryId ) );
    registry.removeLogChannelFileWriterBuffer( jobId );
    assertTrue( registry.getLogChannelFileWriterBufferIds().isEmpty() );
  }
}
