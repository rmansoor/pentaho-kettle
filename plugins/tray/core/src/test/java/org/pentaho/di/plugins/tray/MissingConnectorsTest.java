/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/

package org.pentaho.di.plugins.tray;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.core.exception.KettleDatabaseException;
import org.pentaho.di.core.exception.KettleException;
import org.pentaho.di.core.exception.KettleXMLException;
import org.pentaho.di.core.logging.KettleLogStore;

/** CWBA-802: a pipeline naming a connector type the worker lacks is loaded again once the type was fetched. */
public class MissingConnectorsTest {

  private final List<Object> asked = new ArrayList<>();
  private final AtomicInteger loads = new AtomicInteger();

  @BeforeClass
  public static void logs() {
    KettleLogStore.init();
  }

  @After
  public void restore() {
    MissingConnectors.fetcher = MissingConnectors.BY_EXTENSION_POINT;
  }

  private static KettleException noType() {
    return new KettleXMLException( "Unable to read", new KettleDatabaseException(
      "database type with plugin id [CONNECTOR_PG] couldn't be found!" ) );
  }

  /** Fails the first time with a missing connector type, then loads. */
  private String loadOnceFetched() throws KettleException {
    if ( loads.incrementAndGet() == 1 ) {
      throw noType();
    }
    return "pipeline";
  }

  private void fetcher( Map<String, String> answer ) {
    MissingConnectors.fetcher = ( types, vars ) -> {
      asked.add( types );
      asked.add( vars );
      return answer;
    };
  }

  @Test
  public void aFetchedTypeLetsThePipelineLoad() throws Exception {
    fetcher( Map.of() );
    Map<String, String> vars = Map.of( "HELIX_RUN_ID", "run-1" );
    assertEquals( "pipeline", MissingConnectors.load( this::loadOnceFetched, RunCannotStart.Load.PACKAGE, vars ) );
    assertEquals( 2, loads.get() );
    assertEquals( List.of( List.of( "CONNECTOR_PG" ), vars ), asked );
  }

  @Test
  public void aPluginOffOnTheServerIsNamedSo() throws Exception {
    fetcher( Map.of( "CONNECTOR_PG", MissingConnectors.NOT_IN_USE ) );
    try {
      MissingConnectors.load( this::loadOnceFetched, RunCannotStart.Load.REMOTE, Map.of() );
      fail();
    } catch ( RunCannotStart e ) {
      assertEquals( RunCannotStart.CONNECTOR_OFF, e.reason() );
      assertEquals( List.of( "CONNECTOR_PG" ), e.types() );
    }
    assertEquals( 1, loads.get() );
  }

  @Test
  public void anotherReasonIsAMissingPluginThatSaysWhy() throws Exception {
    fetcher( Map.of( "CONNECTOR_PG", "the run has no grant to fetch it with" ) );
    try {
      MissingConnectors.load( this::loadOnceFetched, RunCannotStart.Load.LOCAL_FILE, Map.of() );
      fail();
    } catch ( RunCannotStart e ) {
      assertEquals( RunCannotStart.CONNECTOR_UNAVAILABLE, e.reason() );
      assertEquals( List.of( "CONNECTOR_PG" ), e.types() );
      assertTrue( e.plain(), e.plain().contains( "CONNECTOR_PG (the run has no grant to fetch it with)" ) );
    }
  }

  @Test
  public void withoutAFetcherTheRunFailsAsBefore() throws Exception {
    MissingConnectors.fetcher = ( types, vars ) -> null;
    try {
      MissingConnectors.load( this::loadOnceFetched, RunCannotStart.Load.PACKAGE, Map.of() );
      fail();
    } catch ( RunCannotStart e ) {
      assertEquals( RunCannotStart.CONNECTOR_OFF, e.reason() );
    }
  }

  @Test
  public void otherLoadErrorsAreNotFetchedFor() throws Exception {
    fetcher( Map.of() );
    KettleException other = new KettleException( "Connection refused" );
    try {
      MissingConnectors.load( () -> {
        throw other;
      }, RunCannotStart.Load.REMOTE, Map.of() );
      fail();
    } catch ( KettleException e ) {
      assertSame( other, e );
    }
    assertTrue( asked.isEmpty() );
  }
}
