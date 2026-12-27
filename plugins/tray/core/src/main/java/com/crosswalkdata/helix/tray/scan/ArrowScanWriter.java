/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeMicroVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.types.DateUnit;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * Writes a scan's rows as an Arrow IPC stream (CWDI-492): the schema of the declared columns, record batches, and the
 * end-of-stream marker. The Arrow types are the ones the data services engine expects for each declared SQL type
 * (its {@code ArrowTypes.sourceType}); a different type there fails the query.
 */
public final class ArrowScanWriter implements AutoCloseable {

  /** Rows per batch at most; a batch also goes out earlier when the pipeline is quiet. */
  public static final int BATCH_ROWS = 4096;
  /** Off-heap memory for one scan's batch at most. */
  static final long MEMORY = 512L * 1024 * 1024;

  private final BufferAllocator allocator;
  private final VectorSchemaRoot root;
  private final Counting out;
  private final ArrowStreamWriter writer;
  private final List<ScanSpec.Column> columns;
  private int pending;

  public ArrowScanWriter( List<ScanSpec.Column> columns, OutputStream out ) {
    this.columns = columns;
    this.out = new Counting( out );
    this.allocator = new RootAllocator( MEMORY );
    this.root = VectorSchemaRoot.create( schema( columns ), allocator );
    this.writer = new ArrowStreamWriter( root, null, this.out );
  }

  /** The Arrow schema for the declared columns. */
  public static Schema schema( List<ScanSpec.Column> columns ) {
    List<Field> fields = new ArrayList<>();
    for ( ScanSpec.Column c : columns ) {
      fields.add( new Field( c.name(), new FieldType( c.nullable(), type( c ), null ), null ) );
    }
    return new Schema( fields );
  }

  /** The Arrow type for a declared SQL type, as the data services engine expects it. */
  static ArrowType type( ScanSpec.Column c ) {
    Integer p = c.precision();
    switch ( c.type() ) {
      case VARCHAR:
        return ArrowType.Utf8.INSTANCE;
      case BIGINT:
        return new ArrowType.Int( 64, true );
      case INTEGER:
        return new ArrowType.Int( 32, true );
      case SMALLINT:
        return new ArrowType.Int( 16, true );
      case DOUBLE:
        return new ArrowType.FloatingPoint( FloatingPointPrecision.DOUBLE );
      case DECIMAL:
        return new ArrowType.Decimal( p == null ? 38 : p, c.scale() == null ? 0 : c.scale(), 128 );
      case DATE:
        return new ArrowType.Date( DateUnit.DAY );
      case TIME:
        return new ArrowType.Time( TimeUnit.MICROSECOND, 64 );
      case TIMESTAMP:
        return new ArrowType.Timestamp( p != null && p > 6 ? TimeUnit.NANOSECOND
          : p != null && p > 3 ? TimeUnit.MICROSECOND : TimeUnit.MILLISECOND, null );
      case TIMESTAMP_WITH_TIME_ZONE:
        return new ArrowType.Timestamp( TimeUnit.MICROSECOND, "UTC" );
      case BOOLEAN:
        return ArrowType.Bool.INSTANCE;
      case VARBINARY:
        return ArrowType.Binary.INSTANCE;
      default:
        throw new IllegalArgumentException( c.type().name() );
    }
  }

  public void start() throws IOException {
    writer.start();
    allocate();
  }

  /** Adds one row of {@link ScanValues#convert} values. */
  public void add( Object[] values ) {
    for ( int i = 0; i < values.length; i++ ) {
      set( root.getVector( i ), pending, values[ i ] );
    }
    pending++;
  }

  public int pending() {
    return pending;
  }

  /** Writes the rows added since the last batch as one batch; nothing when there are none. */
  public void flush() throws IOException {
    if ( pending == 0 ) {
      return;
    }
    root.setRowCount( pending );
    writer.writeBatch();
    out.flush();
    pending = 0;
    allocate();
  }

  /** Writes what is left and the end-of-stream marker. */
  public void end() throws IOException {
    flush();
    writer.end();
    out.flush();
  }

  /** Bytes written so far. */
  public long bytes() {
    return out.count;
  }

  private void allocate() {
    for ( FieldVector v : root.getFieldVectors() ) {
      v.setInitialCapacity( BATCH_ROWS );
      v.allocateNew();
    }
  }

  private static void set( FieldVector v, int i, Object value ) {
    if ( value == null ) {
      v.setNull( i );
      return;
    }
    if ( v instanceof VarCharVector s ) {
      s.setSafe( i, ( (String) value ).getBytes( StandardCharsets.UTF_8 ) );
    } else if ( v instanceof BigIntVector b ) {
      b.setSafe( i, (Long) value );
    } else if ( v instanceof IntVector n ) {
      n.setSafe( i, (Integer) value );
    } else if ( v instanceof SmallIntVector n ) {
      n.setSafe( i, (Short) value );
    } else if ( v instanceof Float8Vector f ) {
      f.setSafe( i, (Double) value );
    } else if ( v instanceof DecimalVector d ) {
      d.setSafe( i, (BigDecimal) value );
    } else if ( v instanceof DateDayVector d ) {
      d.setSafe( i, (Integer) value );
    } else if ( v instanceof TimeMicroVector t ) {
      t.setSafe( i, (Long) value );
    } else if ( v instanceof TimeStampVector t ) {
      t.setSafe( i, (Long) value );
    } else if ( v instanceof BitVector b ) {
      b.setSafe( i, (Boolean) value ? 1 : 0 );
    } else if ( v instanceof VarBinaryVector b ) {
      b.setSafe( i, (byte[]) value );
    } else {
      throw new IllegalStateException( "no writer for " + v.getField() );
    }
  }

  @Override
  public void close() {
    try {
      root.close();
    } finally {
      allocator.close();
    }
  }

  /** Counts what goes out, without closing the servlet's stream. */
  private static final class Counting extends FilterOutputStream {
    long count;

    Counting( OutputStream out ) {
      super( out );
    }

    @Override
    public void write( int b ) throws IOException {
      out.write( b );
      count++;
    }

    @Override
    public void write( byte[] b, int off, int len ) throws IOException {
      out.write( b, off, len );
      count += len;
    }

    @Override
    public void close() throws IOException {
      flush();
    }
  }
}
