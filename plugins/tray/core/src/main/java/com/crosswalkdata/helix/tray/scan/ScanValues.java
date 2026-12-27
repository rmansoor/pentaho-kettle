/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;
import org.pentaho.di.core.exception.KettleValueException;
import org.pentaho.di.core.row.RowMetaInterface;
import org.pentaho.di.core.row.ValueMetaInterface;
import org.pentaho.di.core.row.value.ValueMetaTimestamp;

/**
 * Turns a row of the service step into the values of the scan's columns, in the Java form {@link ArrowScanWriter}
 * writes (CWDI-492). A value that doesn't fit its declared type is an error, never rounded, cut or made null: the
 * engine must get the service's values or a failed scan.
 *
 * <p>Dates, times and timestamps without a zone are the wall-clock values Kettle shows, in this worker's time zone.
 */
public final class ScanValues {

  private final List<ScanSpec.Column> columns;
  private final ZoneId zone;
  private int[] index;
  private RowMetaInterface seen;

  public ScanValues( List<ScanSpec.Column> columns, ZoneId zone ) {
    this.columns = columns;
    this.zone = zone;
  }

  /** The names of the scan's columns that the step doesn't have; empty when it has all of them. */
  public static List<String> missing( List<ScanSpec.Column> columns, RowMetaInterface stepFields ) {
    return columns.stream().map( ScanSpec.Column::name ).filter( n -> stepFields.indexOfValue( n ) < 0 ).toList();
  }

  /** One row's values, in the scan's column order. */
  public Object[] convert( RowMetaInterface rowMeta, Object[] row ) throws KettleValueException {
    if ( rowMeta != seen ) {
      index = new int[ columns.size() ];
      for ( int i = 0; i < index.length; i++ ) {
        index[ i ] = rowMeta.indexOfValue( columns.get( i ).name() );
        if ( index[ i ] < 0 ) {
          throw new KettleValueException( "the service step has no field " + columns.get( i ).name() );
        }
      }
      seen = rowMeta;
    }
    Object[] out = new Object[ columns.size() ];
    for ( int i = 0; i < out.length; i++ ) {
      ValueMetaInterface v = rowMeta.getValueMeta( index[ i ] );
      Object data = row == null || index[ i ] >= row.length ? null : row[ index[ i ] ];
      ScanSpec.Column c = columns.get( i );
      Object value = v.isNull( data ) ? null : value( c, v, data );
      if ( value == null && !c.nullable() ) {
        throw new KettleValueException( "column " + c.name() + " is declared NOT NULL but has a null value" );
      }
      out[ i ] = value;
    }
    return out;
  }

  private Object value( ScanSpec.Column c, ValueMetaInterface v, Object data ) throws KettleValueException {
    switch ( c.type() ) {
      case VARCHAR:
        String s = v.getString( data );
        if ( s != null && c.precision() != null && c.precision() > 0 && s.codePointCount( 0, s.length() ) > c.precision() ) {
          throw wrong( c, "a text longer than " + c.precision() + " characters" );
        }
        return s;
      case BIGINT:
        return v.getInteger( data );
      case INTEGER: {
        Long l = v.getInteger( data );
        if ( l != null && ( l < Integer.MIN_VALUE || l > Integer.MAX_VALUE ) ) {
          throw wrong( c, "a number outside INTEGER" );
        }
        return l == null ? null : l.intValue();
      }
      case SMALLINT: {
        Long l = v.getInteger( data );
        if ( l != null && ( l < Short.MIN_VALUE || l > Short.MAX_VALUE ) ) {
          throw wrong( c, "a number outside SMALLINT" );
        }
        return l == null ? null : l.shortValue();
      }
      case DOUBLE:
        return v.getNumber( data );
      case DECIMAL: {
        BigDecimal b = v.getBigNumber( data );
        if ( b == null ) {
          return null;
        }
        int precision = c.precision() == null ? 38 : c.precision();
        int scale = c.scale() == null ? 0 : c.scale();
        BigDecimal scaled;
        try {
          scaled = b.stripTrailingZeros().setScale( scale, RoundingMode.UNNECESSARY );
        } catch ( ArithmeticException e ) {
          throw wrong( c, "a number with more than " + scale + " decimals" );
        }
        if ( scaled.precision() > precision ) {
          throw wrong( c, "a number too large for DECIMAL(" + precision + "," + scale + ")" );
        }
        return scaled;
      }
      case DATE: {
        Date d = v.getDate( data );
        return d == null ? null : (int) local( d ).toLocalDate().toEpochDay();
      }
      case TIME: {
        Date d = v.getDate( data );
        return d == null ? null : local( d ).toLocalTime().toNanoOfDay() / 1000;
      }
      case TIMESTAMP: {
        LocalDateTime t = timestamp( v, data );
        if ( t == null ) {
          return null;
        }
        long seconds = t.toEpochSecond( ZoneOffset.UTC );
        int precision = c.precision() == null ? 3 : c.precision();
        return precision > 6 ? Math.addExact( Math.multiplyExact( seconds, 1_000_000_000L ), t.getNano() )
          : precision > 3 ? Math.addExact( Math.multiplyExact( seconds, 1_000_000L ), t.getNano() / 1000 )
          : Math.addExact( Math.multiplyExact( seconds, 1000L ), t.getNano() / 1_000_000 );
      }
      case TIMESTAMP_WITH_TIME_ZONE: {
        Instant i = instant( v, data );
        return i == null ? null : Math.addExact( Math.multiplyExact( i.getEpochSecond(), 1_000_000L ), i.getNano() / 1000 );
      }
      case BOOLEAN:
        return v.getBoolean( data );
      case VARBINARY:
        return v.getType() == ValueMetaInterface.TYPE_BINARY ? v.getBinary( data )
          : v.getString( data ).getBytes( StandardCharsets.UTF_8 );
      default:
        throw wrong( c, "a type this worker doesn't send" );
    }
  }

  private LocalDateTime local( Date d ) {
    return LocalDateTime.ofInstant( d.toInstant(), zone );
  }

  private LocalDateTime timestamp( ValueMetaInterface v, Object data ) throws KettleValueException {
    Instant i = instant( v, data );
    return i == null ? null : LocalDateTime.ofInstant( i, zone );
  }

  private static Instant instant( ValueMetaInterface v, Object data ) throws KettleValueException {
    if ( v instanceof ValueMetaTimestamp ts ) {
      Timestamp t = ts.getTimestamp( data );
      return t == null ? null : t.toInstant();
    }
    Date d = v.getDate( data );
    return d == null ? null : d.toInstant();
  }

  private static KettleValueException wrong( ScanSpec.Column c, String what ) {
    return new KettleValueException( "column " + c.name() + " is declared " + c.type() + " but has " + what );
  }
}
