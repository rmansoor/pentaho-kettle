/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.pentaho.di.core.variables.VariableSpace;
import org.pentaho.di.core.vfs.KettleVFS;
import org.pentaho.di.repository.ObjectRevision;
import org.pentaho.di.trans.TransMeta;
import org.pentaho.di.trans.step.StepMeta;
import org.pentaho.di.trans.steps.tableinput.TableInputMeta;

/**
 * Applies a data service scan's push-down to the pipeline before it runs (CWDI-492, design 5.3 and 5.4).
 *
 * <p>Only on the version the service pins: the planner worked its push-down out from that version's steps, and on
 * another one a source step may read other fields or none. On another version the pipeline runs as it is and the
 * scan says so; the data services engine applies the whole query to the rows anyway, so the answer is right, only
 * slower.
 */
public final class SourcePushDown {

  /**
   * What was done, for the end line: a state Tray relays, and notes for the worker's log.
   *
   * @param stopAfter rows after which the scan may stop at the service step (CWDI-511), or 0: set only when every
   *                  filter of the scan was written into the source, so each row that reaches the service step already
   *                  meets the whole WHERE clause and any of them will do for the query's LIMIT
   */
  public record Outcome( String state, List<String> notes, long stopAfter ) {
    public Outcome( String state, List<String> notes ) {
      this( state, notes, 0 );
    }
  }

  /** The name of a step's push-down hook; see {@link #hook}. */
  public static final String HOOK = "applyPushDown";

  private SourcePushDown() {
  }

  /**
   * The version of a loaded pipeline, as a data service pins it: the repository's revision name, or for a file
   * {@code sha256:} and the hex SHA-256 of its bytes.
   */
  public static String version( TransMeta meta, boolean repository ) throws IOException {
    if ( repository ) {
      ObjectRevision r = meta.getObjectRevision();
      return r == null ? null : r.getName();
    }
    if ( meta.getFilename() == null ) {
      return null;
    }
    try ( InputStream in = KettleVFS.getInputStream( meta.getFilename() ) ) {
      MessageDigest sha = MessageDigest.getInstance( "SHA-256" );
      byte[] b = new byte[ 64 * 1024 ];
      for ( int n; ( n = in.read( b ) ) > 0; ) {
        sha.update( b, 0, n );
      }
      return "sha256:" + HexFormat.of().formatHex( sha.digest() );
    } catch ( NoSuchAlgorithmException | org.pentaho.di.core.exception.KettleFileException e ) {
      throw new IOException( e );
    }
  }

  /**
   * Applies the push-down when the version is the pinned one.
   *
   * @param found the loaded pipeline's version (see {@link #version}), or null when unknown
   */
  public static Outcome apply( TransMeta meta, ScanSpec scan, String found ) {
    JsonNode p = scan.pushDown;
    if ( p == null ) {
      return new Outcome( "none", List.of() );
    }
    if ( found == null || !found.equals( scan.version ) ) {
      return new Outcome( "version_mismatch", List.of( "the service pins version " + scan.version + ", this worker "
        + "loaded " + ( found == null ? "a version it can't tell" : found ) + ": the pipeline runs without push-down" ) );
    }
    String stepName = p.path( "step" ).asText( "" );
    StepMeta step = meta.findStep( stepName );
    if ( step == null ) {
      return new Outcome( "not_pushable", List.of( "no source step " + stepName ) );
    }
    Method hook = hook( step.getStepMetaInterface() );
    if ( hook != null ) {
      return applyHook( step, hook, p, meta );
    }
    if ( MongoInputPushDown.isMongoInput( step ) ) {
      return MongoInputPushDown.apply( step, p );
    }
    if ( !( step.getStepMetaInterface() instanceof TableInputMeta ti ) ) {
      return new Outcome( "not_pushable", List.of( "step " + stepName + " takes no push-down on this worker (Table "
        + "input, MongoDB input and steps with a push-down hook do)" ) );
    }
    if ( ti.getDatabaseMeta() == null || ti.getSQL() == null || ti.getSQL().isBlank() ) {
      return new Outcome( "not_pushable", List.of( "step " + stepName + " has no connection or SQL" ) );
    }
    if ( ti.isExecuteEachInputRow() ) {
      return new Outcome( "not_pushable", List.of( "step " + stepName + " runs its SQL once per input row" ) );
    }
    List<String> left = new ArrayList<>();
    SourceSql.Wrapped w;
    try {
      w = SourceSql.wrap( ti.getSQL(), SourceSql.dialect( ti.getDatabaseMeta().getPluginId() ), p,
        ti.isVariableReplacementActive(), left );
    } catch ( IllegalArgumentException e ) {
      return new Outcome( "failed", List.of( e.getMessage() ) );
    }
    ti.setSQL( w.sql() );
    List<String> notes = new ArrayList<>();
    notes.add( "step " + stepName + ": " + w.filtersPushed() + " filter(s)" + ( w.limitPushed() ? " and the limit" : "" )
      + " pushed" );
    return applied( p, notes, left );
  }

  /** The notes, the left-out parts and a stop at the service step when nothing was left out. */
  static Outcome applied( JsonNode p, List<String> notes, List<String> left ) {
    left.forEach( l -> notes.add( "left out " + l ) );
    long stopAfter = 0;
    JsonNode after = p.path( "stopAfter" );
    if ( after.canConvertToLong() && after.longValue() > 0 && after.isIntegralNumber() ) {
      if ( left.isEmpty() ) {
        stopAfter = after.longValue();
        notes.add( "stops after " + stopAfter + " rows at the service step" );
      } else {
        notes.add( "no stop after " + after.longValue() + " rows: a filter was left out" );
      }
    }
    return new Outcome( "applied", notes, stopAfter );
  }

  /**
   * A source step from a plugin this worker can't link (the Connector input of helix-connectors-kettle, CWDI-511)
   * takes the push-down through a public {@code List<String> applyPushDown(String json, VariableSpace space)} on its
   * meta: it narrows its own read for this run and returns each part it left out, without values. Any left-out part
   * keeps the scan from stopping early; the engine applies the whole query either way.
   */
  static Method hook( Object stepMeta ) {
    try {
      Method m = stepMeta.getClass().getMethod( HOOK, String.class, VariableSpace.class );
      return List.class.isAssignableFrom( m.getReturnType() ) ? m : null;
    } catch ( NoSuchMethodException e ) {
      return null;
    }
  }

  private static Outcome applyHook( StepMeta step, Method hook, JsonNode p, TransMeta meta ) {
    List<String> left = new ArrayList<>();
    try {
      Object out = hook.invoke( step.getStepMetaInterface(), p.toString(), meta );
      if ( out instanceof List<?> l ) {
        l.forEach( x -> left.add( String.valueOf( x ) ) );
      }
    } catch ( InvocationTargetException e ) {
      Throwable c = e.getCause() == null ? e : e.getCause();
      return new Outcome( "failed", List.of( "step " + step.getName() + " couldn't take the push-down: "
        + c.getMessage() ) );
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      return new Outcome( "failed", List.of( "step " + step.getName() + " couldn't take the push-down: " + e ) );
    }
    List<String> notes = new ArrayList<>();
    notes.add( "step " + step.getName() + ": push-down handed to the step" );
    return applied( p, notes, left );
  }
}
