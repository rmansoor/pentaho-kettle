/*
 * Copyright 2026 CrossWalk Data. Licensed under the Apache License, Version 2.0 (the "License"); you may not use this
 * file except in compliance with the License. You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0. Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions and limitations.
 */
package com.crosswalkdata.helix.tray.scan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.pentaho.di.trans.step.StepMeta;

/**
 * Push-down into a MongoDB input step (CWDI-525), on the worker side: the step comes from a plugin this worker can't
 * link, so its settings are read and changed through its public getters and setters, for this run only.
 *
 * <p>The step turns each stored value into its field's declared type (the text {@code "5"} becomes the Integer 5),
 * so a MongoDB condition on the stored value can't be exact. Each filter is written <em>wider</em> than the query: a
 * document stays when its value meets the condition, when the value is stored as another type than the one the step
 * converts from, or when it is an array. Every document the step would turn into a matching row is still read, and
 * the data services engine applies the whole query to the rows, so the answer is the same. For the same reason the
 * scan never stops early once a filter is written, and the step has no row limit to push.
 *
 * <p>Left out: text ranges and text {@code <>} (a collection's collation may compare text differently from SQL),
 * {@code IS NULL}, an OR with a term that can't be written, fields whose path has an array part, fields of types other
 * than String, Integer, Number and Boolean, and text values that the step's variable replacement could change.
 */
final class MongoInputPushDown {

  /** The plugin id of the MongoDB input step. */
  static final String STEP_ID = "MongoDbInput";

  static final String META_CLASS = "org.pentaho.di.trans.steps.mongodbinput.MongoDbInputMeta";

  /** A path the step reads as a plain chain of document fields: {@code $.a.b}. */
  private static final Pattern PLAIN_PATH = Pattern.compile( "\\$\\.[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*" );

  private static final Pattern NAME = Pattern.compile( "[A-Za-z_][A-Za-z0-9_]*" );

  private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

  private MongoInputPushDown() {
  }

  static boolean isMongoInput( StepMeta step ) {
    return STEP_ID.equals( step.getStepID() )
      || META_CLASS.equals( step.getStepMetaInterface().getClass().getName() );
  }

  /** A field of the step: its name, the path it reads and the type it converts to. */
  record DocField( String name, String path, String type ) {
  }

  static SourcePushDown.Outcome apply( StepMeta step, JsonNode p ) {
    Object meta = step.getStepMetaInterface();
    String name = step.getName();
    List<DocField> fields;
    String query;
    String projection;
    try {
      if ( flag( meta, "getOutputJson" ) ) {
        return notPushable( name, "outputs whole documents as JSON" );
      }
      if ( flag( meta, "getQueryIsPipeline" ) ) {
        return notPushable( name, "runs an aggregation pipeline" );
      }
      if ( flag( meta, "getExecuteForEachIncomingRow" ) ) {
        return notPushable( name, "runs its query once per input row" );
      }
      fields = fields( meta );
      query = (String) meta.getClass().getMethod( "getJsonQuery" ).invoke( meta );
      projection = (String) meta.getClass().getMethod( "getFieldsName" ).invoke( meta );
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      return new SourcePushDown.Outcome( "failed", List.of( "step " + name + " couldn't be read for push-down: "
        + reason( e ) ) );
    }
    Map<String, DocField> byName = new LinkedHashMap<>();
    fields.forEach( f -> byName.putIfAbsent( f.name(), f ) );

    List<String> left = new ArrayList<>();
    List<ObjectNode> conditions = new ArrayList<>();
    for ( JsonNode f : p.path( "filters" ) ) {
      ObjectNode c = condition( f, byName, left );
      if ( c != null ) {
        conditions.add( c );
      }
    }
    String newQuery = null;
    if ( !conditions.isEmpty() ) {
      ObjectNode pushed = conditions.size() == 1 ? conditions.get( 0 ) : and( conditions );
      newQuery = query == null || query.isBlank() ? pushed.toString()
        : "{\"$and\": [" + query.strip() + ", " + pushed + "]}";
      left.add( "exact filtering: the step converts stored values to its field types, so its filters are written wider "
        + "than the query" );
    }

    String newProjection = null;
    JsonNode columns = p.path( "columns" );
    if ( columns.isArray() ) {
      if ( projection != null && !projection.isBlank() ) {
        left.add( "the columns: the step has a projection of its own" );
      } else {
        newProjection = projection( columns, byName, left );
      }
    }

    JsonNode limit = p.path( "limit" );
    if ( limit.canConvertToLong() && limit.longValue() > 0 ) {
      left.add( "the limit: a MongoDB input has no row limit this worker sets" );
    }

    try {
      if ( newQuery != null ) {
        meta.getClass().getMethod( "setJsonQuery", String.class ).invoke( meta, newQuery );
      }
      if ( newProjection != null ) {
        meta.getClass().getMethod( "setFieldsName", String.class ).invoke( meta, newProjection );
      }
    } catch ( ReflectiveOperationException | RuntimeException e ) {
      return new SourcePushDown.Outcome( "failed", List.of( "step " + name + " couldn't take the push-down: "
        + reason( e ) ) );
    }
    List<String> notes = new ArrayList<>();
    notes.add( "step " + name + ": " + conditions.size() + " filter(s) written as wider MongoDB conditions"
      + ( newProjection != null ? " and a projection" : "" ) );
    return SourcePushDown.applied( p, notes, left );
  }

  private static SourcePushDown.Outcome notPushable( String step, String why ) {
    return new SourcePushDown.Outcome( "not_pushable", List.of( "step " + step + " " + why + ": it takes no "
      + "push-down" ) );
  }

  /** Why a setting couldn't be read or written: the kind of failure and the setting it names, never a value. */
  private static String reason( Throwable e ) {
    Throwable c = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
    return c.getClass().getSimpleName() + ( c instanceof NoSuchMethodException || c instanceof NoSuchFieldException
      ? " " + c.getMessage() : "" );
  }

  private static boolean flag( Object meta, String getter ) throws ReflectiveOperationException {
    Object v = meta.getClass().getMethod( getter ).invoke( meta );
    return Boolean.TRUE.equals( v );
  }

  /** The step's fields, from its list of field objects with public {@code m_fieldName}, {@code m_fieldPath}, ... */
  static List<DocField> fields( Object meta ) throws ReflectiveOperationException {
    Object list = meta.getClass().getMethod( "getMongoFields" ).invoke( meta );
    List<DocField> out = new ArrayList<>();
    if ( list instanceof List<?> l ) {
      for ( Object f : l ) {
        if ( f != null ) {
          out.add( new DocField( text( f, "m_fieldName" ), text( f, "m_fieldPath" ), text( f, "m_kettleType" ) ) );
        }
      }
    }
    return out;
  }

  private static String text( Object o, String field ) throws ReflectiveOperationException {
    Field f = o.getClass().getField( field );
    Object v = f.get( o );
    return v == null ? "" : v.toString();
  }

  private static ObjectNode and( List<ObjectNode> parts ) {
    ObjectNode n = JSON.objectNode();
    ArrayNode a = n.putArray( "$and" );
    parts.forEach( a::add );
    return n;
  }

  private static ObjectNode condition( JsonNode f, Map<String, DocField> fields, List<String> left ) {
    String op = f.path( "op" ).asText( "" );
    if ( op.equals( "AND" ) || op.equals( "OR" ) ) {
      List<ObjectNode> parts = new ArrayList<>();
      List<String> inner = new ArrayList<>();
      for ( JsonNode t : f.path( "terms" ) ) {
        ObjectNode c = condition( t, fields, inner );
        if ( c != null ) {
          parts.add( c );
        } else if ( op.equals( "OR" ) ) {
          left.add( "an OR filter, since one of its terms can't be written: " + String.join( "; ", inner ) );
          return null;
        }
      }
      left.addAll( inner );
      if ( parts.isEmpty() ) {
        return null;
      }
      if ( parts.size() == 1 ) {
        return parts.get( 0 );
      }
      ObjectNode n = JSON.objectNode();
      ArrayNode a = n.putArray( op.equals( "AND" ) ? "$and" : "$or" );
      parts.forEach( a::add );
      return n;
    }
    String column = f.path( "column" ).asText( "" );
    try {
      DocField field = fields.get( column );
      if ( field == null ) {
        throw new Unwritable( "the step has no such field" );
      }
      if ( !PLAIN_PATH.matcher( field.path() ).matches() ) {
        throw new Unwritable( "its path isn't a plain chain of document fields" );
      }
      String key = field.path().substring( 2 );
      if ( op.equals( "IS_NOT_NULL" ) ) {
        // a value the step turns into a row is stored and not null; an array leaf may hold a null element
        return or( one( key, op( "$ne", JSON.nullNode() ) ), one( key, op( "$type", JSON.textNode( "array" ) ) ) );
      }
      List<String> stored = storedTypes( field.type() );
      JsonNode values = f.path( "values" );
      ObjectNode match = switch ( op ) {
        case "EQ" -> guarded( key, stored, op( "$eq", value( values.path( 0 ), field.type() ) ) );
        case "NE" -> {
          text( field.type(), "<>" );
          yield guarded( key, stored, op( "$ne", value( values.path( 0 ), field.type() ) ) );
        }
        case "LT", "LE", "GT", "GE" -> {
          text( field.type(), "a range" );
          String m = switch ( op ) {
            case "LT" -> "$lt";
            case "LE" -> "$lte";
            case "GT" -> "$gt";
            default -> "$gte";
          };
          yield guarded( key, stored, op( m, value( values.path( 0 ), field.type() ) ) );
        }
        case "IN" -> {
          ArrayNode in = JSON.arrayNode();
          for ( JsonNode v : values ) {
            if ( !v.isNull() ) { // x IN (NULL) is never true
              in.add( value( v, field.type() ) );
            }
          }
          yield guarded( key, stored, op( "$in", in ) );
        }
        case "LIKE_PREFIX" -> {
          if ( !field.type().equals( "String" ) ) {
            throw new Unwritable( "a prefix on a field that isn't String" );
          }
          JsonNode v = values.path( 0 );
          if ( !v.isTextual() ) {
            throw new Unwritable( "a prefix that isn't text" );
          }
          // a regular expression compares the stored text as it is, whatever the collection's collation
          ObjectNode r = JSON.objectNode();
          r.put( "$regex", "^" + escapeRegex( checkedText( v.asText() ) ) );
          r.put( "$options", "" );
          yield guarded( key, stored, r );
        }
        case "IS_NULL" -> throw new Unwritable( "IS NULL (the step also gives NULL for values it can't convert)" );
        default -> throw new Unwritable( "an operator this worker doesn't know" );
      };
      return match;
    } catch ( Unwritable e ) {
      left.add( "a filter on " + column + ": " + e.getMessage() );
      return null;
    }
  }

  /** The BSON types the step's conversion to this field type takes as they are. */
  private static List<String> storedTypes( String kettleType ) throws Unwritable {
    return switch ( kettleType ) {
      case "String" -> List.of( "string" );
      case "Integer" -> List.of( "int", "long" );
      case "Number" -> List.of( "double" );
      case "Boolean" -> List.of( "bool" );
      default -> throw new Unwritable( "a field of type " + ( kettleType.isEmpty() ? "unknown" : kettleType ) );
    };
  }

  private static void text( String kettleType, String what ) throws Unwritable {
    if ( kettleType.equals( "String" ) ) {
      throw new Unwritable( "text " + what + " (the collection's collation may compare text differently)" );
    }
  }

  /** The condition, or a value stored as another type than the step converts from, or an array. */
  private static ObjectNode guarded( String key, List<String> stored, ObjectNode condition ) {
    ObjectNode types = JSON.objectNode();
    ArrayNode t = types.putArray( "$type" );
    stored.forEach( t::add );
    return or( one( key, condition ), one( key, op( "$not", types ) ),
      one( key, op( "$type", JSON.textNode( "array" ) ) ) );
  }

  private static ObjectNode or( ObjectNode... parts ) {
    ObjectNode n = JSON.objectNode();
    ArrayNode a = n.putArray( "$or" );
    for ( ObjectNode p : parts ) {
      a.add( p );
    }
    return n;
  }

  private static ObjectNode one( String key, JsonNode v ) {
    ObjectNode n = JSON.objectNode();
    n.set( key, v );
    return n;
  }

  private static ObjectNode op( String name, JsonNode v ) {
    ObjectNode n = JSON.objectNode();
    n.set( name, v );
    return n;
  }

  private static JsonNode value( JsonNode v, String kettleType ) throws Unwritable {
    if ( v.isNull() || v.isMissingNode() ) {
      throw new Unwritable( "a comparison with NULL" );
    }
    switch ( kettleType ) {
      case "String":
        if ( !v.isTextual() ) {
          throw new Unwritable( "a value that isn't text" );
        }
        return JSON.textNode( checkedText( v.asText() ) );
      case "Integer":
      case "Number":
        if ( !v.isNumber() ) {
          throw new Unwritable( "a value that isn't a number" );
        }
        if ( v.isIntegralNumber() ) {
          BigDecimal b = v.decimalValue();
          if ( b.compareTo( BigDecimal.valueOf( Long.MIN_VALUE ) ) < 0
            || b.compareTo( BigDecimal.valueOf( Long.MAX_VALUE ) ) > 0 ) {
            throw new Unwritable( "a number out of range" );
          }
          return JSON.numberNode( b.longValueExact() );
        }
        double d = v.doubleValue();
        if ( !Double.isFinite( d ) || new BigDecimal( d ).compareTo( v.decimalValue() ) != 0 ) {
          throw new Unwritable( "a number MongoDB can't hold exactly" );
        }
        return JSON.numberNode( d );
      case "Boolean":
        if ( !v.isBoolean() ) {
          throw new Unwritable( "a value that isn't a boolean" );
        }
        return JSON.booleanNode( v.booleanValue() );
      default:
        throw new Unwritable( "a field of type " + kettleType );
    }
  }

  /** The step replaces variables in its query: text that looks like one isn't written. */
  private static String checkedText( String s ) throws Unwritable {
    for ( int i = 0; i < s.length(); i++ ) {
      if ( s.charAt( i ) < 0x20 || s.charAt( i ) == 0x7f ) {
        throw new Unwritable( "a text with control characters" );
      }
    }
    if ( s.contains( "$" ) || s.contains( "%%" ) ) {
      throw new Unwritable( "a text that looks like a variable, and the step replaces variables" );
    }
    return s;
  }

  static String escapeRegex( String s ) {
    StringBuilder b = new StringBuilder();
    for ( char c : s.toCharArray() ) {
      if ( "\\^$.|?*+()[]{}".indexOf( c ) >= 0 ) {
        b.append( '\\' );
      }
      b.append( c );
    }
    return b.toString();
  }

  /**
   * A projection of the paths the needed fields read, each cut at its first array part, with a path inside another
   * left to the outer one; {@code {"_id": 1}} when no field is needed.
   */
  private static String projection( JsonNode columns, Map<String, DocField> fields, List<String> left ) {
    TreeSet<String> paths = new TreeSet<>();
    for ( JsonNode c : columns ) {
      DocField f = fields.get( c.asText( "" ) );
      if ( f == null ) {
        left.add( "the columns: the step has no field " + c.asText( "" ) );
        return null;
      }
      String path = f.path();
      if ( !path.startsWith( "$." ) ) {
        left.add( "the columns: field " + f.name() + " has a path this worker doesn't read" );
        return null;
      }
      path = path.substring( 2 );
      int bracket = path.indexOf( '[' );
      if ( bracket >= 0 ) {
        path = path.substring( 0, bracket );
      }
      while ( path.endsWith( "." ) ) {
        path = path.substring( 0, path.length() - 1 );
      }
      for ( String part : path.split( "\\.", -1 ) ) {
        if ( !NAME.matcher( part ).matches() ) {
          left.add( "the columns: field " + f.name() + " has a path this worker doesn't read" );
          return null;
        }
      }
      paths.add( path );
    }
    ObjectNode out = JSON.objectNode();
    String last = null;
    for ( String path : paths ) { // sorted: an outer path comes right before the paths inside it
      if ( last != null && path.startsWith( last + "." ) ) {
        continue;
      }
      out.put( path, 1 );
      last = path;
    }
    if ( out.isEmpty() ) {
      out.put( "_id", 1 );
    }
    return out.toString();
  }

  private static final class Unwritable extends Exception {
    private static final long serialVersionUID = 1L;

    Unwritable( String message ) {
      super( message, null, false, false );
    }
  }
}
