/*! ******************************************************************************
 *
 * Pentaho
 *
 * Copyright (C) 2024 - 2026 by Pentaho Canada Inc. : http://www.pentaho.com
 *
 * Use of this software is governed by the Business Source License included
 * in the LICENSE.TXT file.
 *
 * Change Date: 2030-06-15
 ******************************************************************************/



package org.pentaho.di.core.logging;

public class KettleLoggingEvent {

  private Object message;

  public long timeStamp;

  private LogLevel level;

  /** The line's number in the log buffer that kept it; 0 until one did (CWDI-651). */
  private int bufferLineNr;

  public KettleLoggingEvent() {
    this( null, System.currentTimeMillis(), LogLevel.BASIC );
  }

  public KettleLoggingEvent( Object message, long timeStamp, LogLevel level ) {
    super();
    this.message = message;
    this.timeStamp = timeStamp;
    this.level = level;
  }

  public Object getMessage() {
    return message;
  }

  public void setMessage( Object message ) {
    this.message = message;
  }

  public long getTimeStamp() {
    return timeStamp;
  }

  public void setTimeStamp( long timeStamp ) {
    this.timeStamp = timeStamp;
  }

  public LogLevel getLevel() {
    return level;
  }

  public void setLevel( LogLevel level ) {
    this.level = level;
  }

  /**
   * The number the log buffer gave this line when it kept it, the same as its {@link BufferLine#getNr()}. Listeners of
   * the buffer see it set; 0 for a line the buffer didn't keep.
   */
  public int getBufferLineNr() {
    return bufferLineNr;
  }

  public void setBufferLineNr( int bufferLineNr ) {
    this.bufferLineNr = bufferLineNr;
  }

}
