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

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Rows on their way from a transformation's step to the caller of {@code trayRows} (CWDI-332). The step's thread puts
 * each row in; the servlet's thread takes them out and writes them. The queue is small, so a slow caller slows the
 * transformation down instead of filling the worker's memory. Once closed, nothing more goes in and the step's thread
 * is never left waiting.
 */
final class RowFeed {

  /** How many rows wait at most. */
  static final int CAPACITY = 1024;

  /** What {@link #take} gives back. */
  sealed interface Item permits Row, Values, End {
  }

  /** One row, already written as a JSON array. */
  record Row( String json ) implements Item {
  }

  /** One row of a data service scan (CWDI-492): its values, already in the declared column types. */
  record Values( Object[] values ) implements Item {
  }

  /** The transformation ended; {@code error} is null when it went well. */
  record End( String error ) implements Item {
  }

  private final BlockingQueue<Item> queue = new ArrayBlockingQueue<>( CAPACITY + 1 );
  private volatile boolean closed;

  /** From the step's thread. Waits while the queue is full; returns false once the feed is closed. */
  boolean put( String json ) {
    return offer( new Row( json ) );
  }

  /** As {@link #put(String)}, for a scan's row. */
  boolean put( Object[] values ) {
    return offer( new Values( values ) );
  }

  private boolean offer( Item row ) {
    try {
      while ( !closed ) {
        if ( queue.offer( row, 100, TimeUnit.MILLISECONDS ) ) {
          return true;
        }
      }
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
    return false;
  }

  /** The transformation has ended. Waits for room like a row, so it comes after the last one. */
  void end( String error ) {
    End end = new End( error );
    try {
      while ( !closed ) {
        if ( queue.offer( end, 100, TimeUnit.MILLISECONDS ) ) {
          return;
        }
      }
    } catch ( InterruptedException e ) {
      Thread.currentThread().interrupt();
    }
  }

  /** The next item, or null when none came within {@code millis}. */
  Item take( long millis ) throws InterruptedException {
    return queue.poll( Math.max( 0, millis ), TimeUnit.MILLISECONDS );
  }

  /** No more rows are wanted. */
  void close() {
    closed = true;
    queue.clear();
  }

  boolean isClosed() {
    return closed;
  }
}
