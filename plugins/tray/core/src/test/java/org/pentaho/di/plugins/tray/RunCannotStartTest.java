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
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleMissingPluginsException;
import org.pentaho.di.core.exception.KettleXMLException;
import org.pentaho.di.core.plugins.StepPluginType;

/** Which load errors are the pipeline's (CWDI-387). */
public class RunCannotStartTest {

  @Test
  public void aMissingPluginIsThePipelinesWhereverItWasLoadedFrom() {
    KettleMissingPluginsException missing = new KettleMissingPluginsException( "missing" );
    missing.addMissingPluginDetails( StepPluginType.class, "SomeStep" );
    KettleException wrapped = new KettleException( "Unable to load", missing );
    for ( RunCannotStart.Load from : RunCannotStart.Load.values() ) {
      KettleException e = RunCannotStart.ofLoad( wrapped, from );
      assertTrue( from.name(), e instanceof RunCannotStart );
      assertEquals( RunCannotStart.MISSING_PLUGIN, ( (RunCannotStart) e ).reason() );
      assertTrue( ( (RunCannotStart) e ).plain().contains( "SomeStep" ) );
    }
  }

  @Test
  public void anXmlErrorIsThePipelinesOnlyForAPackageOrALocalFile() {
    KettleXMLException xml = new KettleXMLException( "Error reading transformation",
      new KettleException( "Unexpected end of file\nat line 1" ) );
    RunCannotStart local = (RunCannotStart) RunCannotStart.ofLoad( xml, RunCannotStart.Load.LOCAL_FILE );
    assertEquals( RunCannotStart.CANNOT_LOAD, local.reason() );
    assertEquals( "the pipeline couldn't be read: Unexpected end of file", local.plain() );
    assertSame( xml, RunCannotStart.ofLoad( xml, RunCannotStart.Load.REMOTE ) );
  }

  @Test
  public void otherErrorsAreThePipelinesOnlyForAPackage() {
    KettleException other = new KettleException( "Connection refused" );
    assertSame( other, RunCannotStart.ofLoad( other, RunCannotStart.Load.LOCAL_FILE ) );
    assertSame( other, RunCannotStart.ofLoad( other, RunCannotStart.Load.REMOTE ) );
    assertEquals( RunCannotStart.CANNOT_LOAD,
      ( (RunCannotStart) RunCannotStart.ofLoad( other, RunCannotStart.Load.PACKAGE ) ).reason() );
  }

  @Test
  public void theMessageIsShort() {
    assertTrue( new RunCannotStart( RunCannotStart.CANNOT_LOAD, "x".repeat( 2000 ) ).plain().length() <= 503 );
  }

  /** CWBA-817: the worker took the connector type back because its plugin is off on the server; the run says so. */
  @Test
  public void aConnectorTypeTheWorkerTookBackIsNamed() {
    KettleException load = new KettleXMLException( "Unable to read the transformation",
      new KettleException( "Unable to load database connection info from XML node",
        new org.pentaho.di.core.exception.KettleDatabaseException(
          "database type with plugin id [CONNECTOR_POSTGRESQL] couldn't be found!" ) ) );
    for ( RunCannotStart.Load from : RunCannotStart.Load.values() ) {
      KettleException e = RunCannotStart.ofLoad( load, from );
      assertTrue( from.name(), e instanceof RunCannotStart );
      RunCannotStart c = (RunCannotStart) e;
      assertEquals( RunCannotStart.CONNECTOR_OFF, c.reason() );
      assertEquals( java.util.List.of( "CONNECTOR_POSTGRESQL" ), c.types() );
      assertEquals( "this worker has no connector type CONNECTOR_POSTGRESQL: its plugin is turned off or removed on the server",
        c.plain() );
      assertEquals( c.types(), c.masked().types() );
    }
  }

  @Test
  public void anotherMissingDatabaseTypeIsAMissingPlugin() {
    KettleException load = new KettleException( "Unable to load",
      new org.pentaho.di.core.exception.KettleDatabaseException(
        "database type with plugin id [SOMEDB] couldn't be found!" ) );
    RunCannotStart c = (RunCannotStart) RunCannotStart.ofLoad( load, RunCannotStart.Load.REMOTE );
    assertEquals( RunCannotStart.MISSING_PLUGIN, c.reason() );
    assertEquals( "this worker has no database type SOMEDB", c.plain() );
    assertTrue( c.types().isEmpty() );
  }
}
