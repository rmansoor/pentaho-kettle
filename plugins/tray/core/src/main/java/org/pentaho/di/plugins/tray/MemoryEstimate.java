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

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pentaho.di.core.RowSet;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.row.ValueMetaInterface;
import org.pentaho.di.job.Job;
import org.pentaho.di.job.entries.job.JobEntryJob;
import org.pentaho.di.job.entries.trans.JobEntryTrans;
import org.pentaho.di.trans.Trans;
import org.pentaho.di.trans.step.StepDataInterface;
import org.pentaho.di.trans.step.StepInterface;
import org.pentaho.di.trans.step.StepMetaDataCombi;

/**
 * About how much memory a run holds (CWDI-444): an estimate, never exact. It counts
 * <ul>
 *   <li>the rows waiting in the buffers between its steps, and</li>
 *   <li>the rows kept by steps known to keep them in memory: Sort rows (before it spills to disk), Memory group by,
 *       Stream lookup, Database lookup's cache and Join rows (cartesian product)'s cache,</li>
 * </ul>
 * each row at a size estimated from its layout. Anything else a step keeps isn't counted; the guard's heap figure still
 * sees it. A job counts the transformations and jobs it runs now.
 */
final class MemoryEstimate {

  /** Fields of the known steps' data that hold rows, by the data class's simple name. */
  static final Map<String, List<String>> HOLDERS = Map.of(
    "SortRowsData", List.of( "buffer" ),
    "MemoryGroupByData", List.of( "map" ),
    "StreamLookupData", List.of( "look", "list", "hashIndex", "longIndex" ),
    "DatabaseLookupData", List.of( "cache" ),
    "JoinRowsData", List.of( "cache" ) );

  /** A row of unknown layout. */
  static final long UNKNOWN_ROW_BYTES = 256;
  /** A text value of unknown length. */
  static final int UNKNOWN_TEXT_LENGTH = 32;
  private static final int MAX_DEPTH = 16;

  private MemoryEstimate() {
  }

  static long of( Trans trans ) {
    return of( trans, 0 );
  }

  static long of( Job job ) {
    return of( job, 0 );
  }

  private static long of( Trans trans, int depth ) {
    List<StepMetaDataCombi> steps = trans.getSteps();
    if ( steps == null || depth > MAX_DEPTH ) {
      return 0;
    }
    long bytes = 0;
    Set<RowSet> counted = java.util.Collections.newSetFromMap( new IdentityHashMap<>() );
    for ( StepMetaDataCombi c : steps ) {
      StepInterface s = c.step;
      if ( s == null ) {
        continue;
      }
      // each buffer once: one step's output is the next one's input
      for ( List<RowSet> sets : List.of( safe( s.getInputRowSets() ), safe( s.getOutputRowSets() ) ) ) {
        for ( RowSet r : sets ) {
          if ( r != null && counted.add( r ) ) {
            bytes += r.size() * rowBytes( r.getRowMeta() );
          }
        }
      }
      long held = held( c.data );
      if ( held > 0 ) {
        bytes += held * rowBytes( s instanceof org.pentaho.di.trans.step.BaseStep b ? b.getInputRowMeta() : null );
      }
    }
    return bytes;
  }

  private static long of( Job job, int depth ) {
    if ( depth > MAX_DEPTH ) {
      return 0;
    }
    long bytes = 0;
    Map<?, JobEntryTrans> trans = job.getActiveJobEntryTransformations();
    for ( JobEntryTrans e : trans == null ? List.<JobEntryTrans>of() : List.copyOf( trans.values() ) ) {
      Trans t = e == null ? null : e.getTrans();
      if ( t != null ) {
        bytes += of( t, depth + 1 );
      }
    }
    Map<?, JobEntryJob> jobs = job.getActiveJobEntryJobs();
    for ( JobEntryJob e : jobs == null ? List.<JobEntryJob>of() : List.copyOf( jobs.values() ) ) {
      Job j = e == null ? null : e.getJob();
      if ( j != null && j != job ) {
        bytes += of( j, depth + 1 );
      }
    }
    return bytes;
  }

  private static List<RowSet> safe( List<RowSet> sets ) {
    return sets == null ? List.of() : List.copyOf( sets );
  }

  /** The rows a known step keeps, from its data; 0 for any other step. */
  static long held( StepDataInterface data ) {
    if ( data == null ) {
      return 0;
    }
    List<String> fields = HOLDERS.get( data.getClass().getSimpleName() );
    if ( fields == null ) {
      return 0;
    }
    long rows = 0;
    for ( String name : fields ) {
      try {
        Field f = data.getClass().getField( name );
        rows += count( f.get( data ), 0 );
      } catch ( ReflectiveOperationException | RuntimeException e ) {
        // a Kettle whose step keeps it elsewhere: not counted
      }
    }
    return rows;
  }

  /** How many rows a value holds: a collection's or map's size, an array's length, or a cache's inner table's. */
  static long count( Object v, int depth ) {
    if ( v == null || depth > 2 ) {
      return 0;
    }
    if ( v instanceof Collection<?> c ) {
      return c.size();
    }
    if ( v instanceof Map<?, ?> m ) {
      return m.size();
    }
    if ( v.getClass().isArray() ) {
      int n = Array.getLength( v );
      if ( n > 0 && !v.getClass().getComponentType().isPrimitive() && Array.get( v, 0 ) instanceof Collection<?> ) {
        long sum = 0;
        for ( int i = 0; i < n; i++ ) {
          sum += count( Array.get( v, i ), depth + 1 );
        }
        return sum;
      }
      return n;
    }
    for ( String method : new String[] { "size", "getSize" } ) {
      try {
        Object n = v.getClass().getMethod( method ).invoke( v );
        if ( n instanceof Number num ) {
          return num.longValue();
        }
      } catch ( ReflectiveOperationException | RuntimeException e ) {
        // try the next
      }
    }
    for ( String name : new String[] { "map", "data", "keys" } ) {
      try {
        Field f = v.getClass().getDeclaredField( name );
        f.setAccessible( true );
        long n = count( f.get( v ), depth + 1 );
        if ( n > 0 ) {
          return n;
        }
      } catch ( ReflectiveOperationException | RuntimeException e ) {
        // try the next
      }
    }
    return 0;
  }

  /** A row's estimated size from its layout: the array, and each value by its type. */
  static long rowBytes( RowMetaInterface meta ) {
    if ( meta == null || meta.size() == 0 ) {
      return UNKNOWN_ROW_BYTES;
    }
    long bytes = 16 + 8L * meta.size();
    for ( ValueMetaInterface v : meta.getValueMetaList() ) {
      bytes += valueBytes( v );
    }
    return bytes;
  }

  static long valueBytes( ValueMetaInterface v ) {
    int length = v.getLength();
    switch ( v.getType() ) {
      case ValueMetaInterface.TYPE_STRING:
        int chars = length > 0 && length <= 4096 ? length : UNKNOWN_TEXT_LENGTH;
        return 40 + chars;
      case ValueMetaInterface.TYPE_BINARY:
        return 16 + ( length > 0 && length <= 1 << 20 ? length : 256 );
      case ValueMetaInterface.TYPE_BIGNUMBER:
        return 64;
      case ValueMetaInterface.TYPE_DATE:
      case ValueMetaInterface.TYPE_TIMESTAMP:
        return 24;
      default:
        return 16;
    }
  }
}
