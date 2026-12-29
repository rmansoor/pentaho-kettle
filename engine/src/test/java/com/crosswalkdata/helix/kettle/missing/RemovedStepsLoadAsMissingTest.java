/* SPDX-FileCopyrightText: 2026 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package com.crosswalkdata.helix.kettle.missing;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.pentaho.di.core.KettleEnvironment;
import org.pentaho.di.job.JobMeta;
import org.pentaho.di.job.entries.missing.MissingEntry;
import org.pentaho.di.junit.rules.RestorePDIEngineEnvironment;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.missing.MissingTrans;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * CWBA-1150 removed RSS Input, RSS Output, HL7 Input and the HL7 MLLP job entries. A transformation or job that still
 * names them must open, with those steps and entries as missing plugins (shown as such, and refused at run time), not
 * fail to load.
 */
public class RemovedStepsLoadAsMissingTest {

  @ClassRule public static RestorePDIEngineEnvironment env = new RestorePDIEngineEnvironment();

  @BeforeClass
  public static void init() throws Exception {
    KettleEnvironment.init();
  }

  private static String step( String name, String type ) {
    return "<step><name>" + name + "</name><type>" + type + "</type><distribute>Y</distribute><copies>1</copies>"
      + "<GUI><xloc>10</xloc><yloc>10</yloc><draw>Y</draw></GUI></step>";
  }

  private static String entry( String name, String type ) {
    return "<entry><name>" + name + "</name><description/><type>" + type + "</type>"
      + "<parallel>N</parallel><draw>Y</draw><nr>0</nr><xloc>10</xloc><yloc>10</yloc></entry>";
  }

  @Test
  public void aTransformationWithTheRemovedStepsOpensWithThemAsMissingPlugins() throws Exception {
    String ktr = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><transformation><info><name>removed-steps</name></info>"
      + step( "feed in", "RssInput" ) + step( "feed out", "RssOutput" ) + step( "hl7", "HL7Input" )
      + step( "kept", "Dummy" ) + "</transformation>";

    TransMeta meta = new TransMeta( new ByteArrayInputStream( ktr.getBytes( StandardCharsets.UTF_8 ) ), null, false,
      null, null );

    assertEquals( "every step is there, none is dropped", 4, meta.nrSteps() );
    assertTrue( meta.hasMissingPlugins() );
    List<String> missing = meta.getMissingTrans().stream().map( MissingTrans::getMissingPluginId ).sorted()
      .collect( Collectors.toList() );
    assertEquals( List.of( "HL7Input", "RssInput", "RssOutput" ), missing );
    StepMeta kept = meta.findStep( "kept" );
    assertTrue( "an installed step is unaffected", !( kept.getStepMetaInterface() instanceof MissingTrans ) );
    assertTrue( meta.findStep( "feed in" ).getStepMetaInterface() instanceof MissingTrans );
  }

  @Test
  public void aJobWithTheRemovedEntriesOpensWithThemAsMissingPlugins() throws Exception {
    String kjb = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><job><name>removed-entries</name><entries>"
      + "<entry><name>START</name><description/><type>SPECIAL</type><start>Y</start><dummy>N</dummy>"
      + "<repeat>N</repeat><schedulerType>0</schedulerType><intervalSeconds>0</intervalSeconds>"
      + "<intervalMinutes>60</intervalMinutes><hour>12</hour><minutes>0</minutes><weekDay>1</weekDay>"
      + "<DayOfMonth>1</DayOfMonth><parallel>N</parallel><draw>Y</draw><nr>0</nr><xloc>0</xloc><yloc>0</yloc></entry>"
      + entry( "mllp in", "HL7MLLPInput" ) + entry( "mllp ack", "HL7MLLPAcknowledge" )
      + "</entries><hops/></job>";

    JobMeta meta = new JobMeta( new ByteArrayInputStream( kjb.getBytes( StandardCharsets.UTF_8 ) ), null, null );

    assertEquals( 3, meta.nrJobEntries() );
    assertTrue( meta.hasMissingPlugins() );
    List<String> missing = meta.getMissingEntries().stream().map( MissingEntry::getMissingPluginId ).sorted()
      .collect( Collectors.toList() );
    assertEquals( List.of( "HL7MLLPAcknowledge", "HL7MLLPInput" ), missing );
  }
}
