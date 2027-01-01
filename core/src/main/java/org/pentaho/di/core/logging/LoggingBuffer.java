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

import com.google.common.annotations.VisibleForTesting;
import org.apache.commons.lang3.mutable.MutableInt;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.util.Utils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.NoSuchElementException;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * This class keeps the last N lines in a buffer
 *
 * @author matt
 */
public class LoggingBuffer {
  private String name;

  private ConcurrentSkipListMap<Integer, BufferLine> buffer;

  //Keeps track of the lead line number sent for a tail.  So the next time it can start from there instead of filtering
  //the entire buffer.  This matters when bufferSize is large
  private Map<String, Integer> tailMap = new ConcurrentHashMap<>();

  private ReadWriteLock lock = new ReentrantReadWriteLock();

  private int bufferSize;

  /** [helix] CWDI-650: the most lines per run; 0 = no cap per run. */
  private volatile int perRunSize;
  /** [helix] CWDI-650: the lines in the buffer of each run with a cap, by the run's channel id. */
  private final Map<String, RunLines> runs = new ConcurrentHashMap<>();
  /** [helix] CWDI-650: the lines of each channel's run, by channel id ({@link #NO_RUN} for a channel of no run). */
  private final Map<String, RunLines> runOfChannel = new ConcurrentHashMap<>();
  private static final RunLines NO_RUN = new RunLines( "" );
  private static final int RUN_OF_CHANNEL_MAX = 100_000;

  private KettleLogLayout layout;

  private List<KettleLoggingEventListener> eventListeners;
  private volatile UnaryOperator<KettleLoggingEvent> filter;
  /** [helix] CWDI-657: hears of each line dropped for the buffer's size or age. */
  private volatile java.util.function.Consumer<BufferLine> dropListener;

  private LoggingRegistry loggingRegistry = LoggingRegistry.getInstance();

  public LoggingBuffer( int bufferSize ) {
    this.bufferSize = bufferSize;
    buffer = new ConcurrentSkipListMap<>();
    layout = new KettleLogLayout( true );
    eventListeners = new CopyOnWriteArrayList<>();
  }

  /**
   * @return the number (sequence, 1..N) of the last log line. If no records are present in the buffer, 0 is returned.
   */
  public int getLastBufferLineNr() {
    try {
      return buffer.lastKey();
    } catch ( NoSuchElementException e ) {
      return 0; //This is the contract
    }
  }

  /**
   * @param channelId      channel IDs to grab
   * @param includeGeneral include general log lines
   * @param from
   * @param to
   * @return
   */
  public List<KettleLoggingEvent> getLogBufferFromTo( List<String> channelId, boolean includeGeneral, int from,
                                                      int to ) {
    return getLogBufferFromTo( channelId, includeGeneral, from, to, 0, "" );
  }

  /**
   * @param channelId      channel IDs to grab
   * @param includeGeneral include general log lines
   * @param from
   * @param to
   * @param tailLines Limit output to the last {tailLines} lines if non-zero
   * @return
   */
  public List<KettleLoggingEvent> getLogBufferFromTo( List<String> channelId, boolean includeGeneral, int from,
                                                      int to, int tailLines, String parentLogChannelId ) {

    if ( from > to ) {
      return Collections.<KettleLoggingEvent>emptyList();
    }
    Integer lastLineUsed;
    if ( tailLines > 0 && !Utils.isEmpty( parentLogChannelId )
      && ( lastLineUsed = tailMap.get( parentLogChannelId ) ) != null ) {
      from = Math.max( from, lastLineUsed );
    }

    //System.out.println(
    //  "****" + channelId.get( 0 ) + "   size:" + channelId.size() + "  general:" + includeGeneral + "  from:" + from
    //    + "  to:" + to + "  tailLines: " + tailLines );

    Stream<BufferLine> bufferStream = buffer.subMap( from, true, to, true ).values().stream();
    if ( !Utils.isEmpty( channelId ) ) {
      bufferStream = bufferStream.filter( line -> {
        String logChannelId = getLogChId( line );
        return includeGeneral ? isGeneral( logChannelId ) || channelId.contains( logChannelId )
          : channelId.contains( logChannelId );
      } );
    }

    if ( tailLines > 0 ) {
      //We have to make a list so we can get the line number since we can't tap a stream twice
      List<BufferLine> bl = bufferStream.collect( Collectors.toList() );
      int count = bl.size();  //Is this expensive? Not sure but just compute it once
      if ( count > tailLines ) {
        bl = bl.subList( count - tailLines, count );
        tailMap.put( parentLogChannelId, bl.get( 0 ).getNr() ); //remember the first item so we can start there next time
      }
      return bl.stream().map( BufferLine:: getEvent ).collect( Collectors.toList() );
    }

    return bufferStream.map( BufferLine::getEvent ).collect( Collectors.toList() );

  }

  /**
   * @param parentLogChannelId the parent log channel ID to grab
   * @param includeGeneral     include general log lines
   * @param from
   * @param to
   * @return
   */
  public List<KettleLoggingEvent> getLogBufferFromTo( String parentLogChannelId, boolean includeGeneral, int from,
                                                      int to ) {
    return getLogBufferFromTo( parentLogChannelId, includeGeneral, from, to, 0 );
  }

  /**
   * @param parentLogChannelId the parent log channel ID to grab
   * @param includeGeneral     include general log lines
   * @param from
   * @param to
   * @param tailLines Limit output to the last {tailLines} lines, if non-zero
   * @return
   */
  public List<KettleLoggingEvent> getLogBufferFromTo( String parentLogChannelId, boolean includeGeneral, int from,
                                                      int to, int tailLines ) {
    // Typically, the log channel id is the one from the transformation or job running currently.
    // However, we also want to see the details of the steps etc.
    // So we need to look at the parents all the way up if needed...
    //
    List<String> childIds = loggingRegistry.getLogChannelChildren( parentLogChannelId );

    return getLogBufferFromTo( childIds, includeGeneral, from, to, tailLines, parentLogChannelId );
  }

  public StringBuffer getBuffer( String parentLogChannelId, boolean includeGeneral, int startLineNr, int endLineNr ) {
    return getBuffer( parentLogChannelId, includeGeneral, startLineNr, endLineNr, 0 );
  }

  public StringBuffer getBuffer( String parentLogChannelId, boolean includeGeneral, int startLineNr, int endLineNr,
                                 int tailLines ) {
    StringBuilder eventBuffer = new StringBuilder( 10000 );

    List<KettleLoggingEvent> events = getLogBufferFromTo( parentLogChannelId, includeGeneral, startLineNr, endLineNr, tailLines );
    for ( KettleLoggingEvent event : events ) {
      eventBuffer.append( layout.format( event ) ).append( Const.CR );
    }

    return new StringBuffer( eventBuffer );
  }

  public StringBuffer getBuffer( String parentLogChannelId, boolean includeGeneral ) {
    return getBuffer( parentLogChannelId, includeGeneral, 0 );
  }

  public StringBuffer getBuffer( String parentLogChannelId, boolean includeGeneral, int startLineNr ) {
    return getBuffer( parentLogChannelId, includeGeneral, startLineNr, getLastBufferLineNr() );
  }

  /**
   * This method also returns the last line number tapped to the sender in the form of a mutableInt
   * @param parentLogChannelId
   * @param includeGeneral
   * @param newLastNr receives the starting line number, returns the getLastBufferLineNr() to the caller
   * @return
   */
  public StringBuffer getBuffer( String parentLogChannelId, boolean includeGeneral, MutableInt newLastNr ) {
    int startLine = newLastNr.addAndGet( 1 );
    newLastNr.setValue( getLastBufferLineNr() );
    return getBuffer( parentLogChannelId, includeGeneral, startLine, newLastNr.getValue() );
  }

  public StringBuffer getBuffer() {
    return getBuffer( null, true );
  }

  public void close() {
  }

  public void doAppend( KettleLoggingEvent event ) {
    if ( event.getMessage() instanceof LogMessage ) {
      BufferLine bufferLine = new BufferLine( event );
      event.setBufferLineNr( bufferLine.getNr() ); // CWDI-651: listeners learn where the line is in this buffer
      int perRun = perRunSize;
      if ( perRun > 0 ) {
        appendToRun( bufferLine, perRun );
      } else {
        buffer.put( bufferLine.getNr(), bufferLine );
      }
      while ( bufferSize > 0 && buffer.size() > bufferSize ) {
        Map.Entry<Integer, BufferLine> oldest = buffer.pollFirstEntry();
        if ( oldest != null ) {
          removed( oldest.getValue() );
          dropped( oldest.getValue() );
        }
      }
    }
  }

  /**
   * [helix] CWDI-650: the lines of one run in the buffer. {@code live} counts them: up when a line goes in, down when one
   * comes out, whoever takes it out. Appending costs a map lookup and a count; the run's oldest lines are taken out in
   * a batch once the run is {@link #slack} lines over its cap.
   */
  static final class RunLines {
    private final String run;
    private final java.util.concurrent.atomic.AtomicInteger live = new java.util.concurrent.atomic.AtomicInteger();
    /** Set while one thread takes the run's oldest lines out. */
    private final java.util.concurrent.atomic.AtomicBoolean trimming = new java.util.concurrent.atomic.AtomicBoolean();
    /**
     * Every line of the run below this number has left already: a trim starts here. Written only while
     * {@link #trimming} is held.
     */
    private volatile int from;
    /** Emptied and no longer in {@link #runs}: no line may join it. */
    private volatile boolean retired;

    RunLines( String run ) {
      this.run = run;
    }
  }

  /** How far past its cap a run may go before its oldest lines are taken out: 1/32 of the cap. */
  static int slack( int perRun ) {
    return perRun >> 5;
  }

  private void appendToRun( BufferLine line, int perRun ) {
    String channelId = ( (LogMessage) line.getEvent().getMessage() ).getLogChannelId();
    RunLines lines = runOf( channelId );
    if ( lines == null ) {
      buffer.put( line.getNr(), line );
      return;
    }
    if ( lines.retired ) {
      // emptied and removed: the run's next lines start a new one
      lines = runs.computeIfAbsent( lines.run, RunLines::new );
      runOfChannel.put( channelId, lines );
    }
    line.run = lines;
    buffer.put( line.getNr(), line );
    if ( lines.live.incrementAndGet() > perRun + slack( perRun ) ) {
      trim( lines, perRun );
    }
  }

  /**
   * Takes the run's oldest lines out until it is at its cap, unless another thread does already (that one then also takes
   * the lines that come meanwhile).
   */
  private void trim( RunLines lines, int perRun ) {
    int bound = perRun + slack( perRun );
    while ( lines.live.get() > bound && lines.trimming.compareAndSet( false, true ) ) {
      List<BufferLine> over = new ArrayList<>();
      try {
        Iterator<BufferLine> it = buffer.tailMap( lines.from, true ).values().iterator();
        while ( lines.live.get() > perRun && it.hasNext() ) {
          BufferLine l = it.next();
          if ( l.run == lines && buffer.remove( l.getNr(), l ) ) {
            lines.live.decrementAndGet();
            lines.from = l.getNr() + 1;
            over.add( l );
          }
        }
      } finally {
        lines.trimming.set( false );
      }
      over.forEach( this::dropped );
    }
  }

  /** A line left the buffer: it no longer counts against its run. */
  private void removed( BufferLine line ) {
    RunLines lines = line.run;
    if ( lines == null ) {
      return;
    }
    if ( lines.live.decrementAndGet() <= 0 ) {
      synchronized ( lines ) {
        if ( lines.live.get() <= 0 && !lines.retired ) {
          lines.retired = true;
          runs.remove( lines.run, lines );
        }
      }
    }
  }

  /** Takes a line out of the buffer, if it is still there. */
  private BufferLine take( int nr ) {
    BufferLine line = buffer.remove( nr );
    if ( line != null ) {
      removed( line );
    }
    return line;
  }

  /**
   * The lines of a channel's run: the top transformation or job above it (the channel itself included), as a Carte or
   * Tray run is. Null for a channel of no run. What is remembered may have been retired since: the caller checks.
   */
  private RunLines runOf( String channelId ) {
    if ( channelId == null ) {
      return null;
    }
    RunLines lines = runOfChannel.get( channelId );
    if ( lines == null ) {
      LoggingObjectInterface at = loggingRegistry.getLoggingObject( channelId );
      if ( at == null ) {
        return null; // not registered (yet): don't remember
      }
      String run = null;
      for ( int depth = 0; at != null && depth < 1000; depth++ ) {
        LoggingObjectType type = at.getObjectType();
        if ( type == LoggingObjectType.TRANS || type == LoggingObjectType.JOB ) {
          run = at.getLogChannelId();
        }
        at = at.getParent();
      }
      lines = run == null ? NO_RUN : runs.computeIfAbsent( run, RunLines::new );
      if ( runOfChannel.size() >= RUN_OF_CHANNEL_MAX ) {
        runOfChannel.clear();
      }
      runOfChannel.put( channelId, lines );
    }
    return lines == NO_RUN ? null : lines;
  }

  public void setName( String name ) {
    this.name = name;
  }

  public String getName() {
    return name;
  }

  public void setLayout( KettleLogLayout layout ) {
    this.layout = layout;
  }

  public KettleLogLayout getLayout() {
    return layout;
  }

  public boolean requiresLayout() {
    return true;
  }

  public void clear() {
    buffer.clear();
    for ( RunLines lines : runs.values() ) {
      lines.retired = true;
    }
    runs.clear();
    runOfChannel.clear();
  }

  /**
   * @return the maximum number of lines that this buffer contains, 0 or lower means: no limit
   */
  public int getMaxNrLines() {
    return bufferSize;
  }

  /**
   * @param maxNrLines the maximum number of lines that this buffer should contain, 0 or lower means: no limit
   */
  public void setMaxNrLines( int maxNrLines ) {
    this.bufferSize = maxNrLines;
  }

  /**
   * [helix] CWDI-650
   *
   * @return the most lines one run keeps in this buffer; 0 or lower means: no cap per run
   */
  public int getMaxNrLinesPerRun() {
    return perRunSize;
  }

  /**
   * [helix] CWDI-650: caps the lines each run (the top transformation or job above a line's channel, with everything
   * under it) keeps in this buffer. Past the cap the run's own oldest lines leave, and the drop listener hears of them as
   * of any line dropped for the buffer's size. Lines of no run (general lines) are not capped per run. The shared cap
   * ({@link #setMaxNrLines}) and line numbers are as before.
   *
   * @param maxNrLines the most lines per run; 0 or lower means: no cap per run
   */
  public void setMaxNrLinesPerRun( int maxNrLines ) {
    this.perRunSize = Math.max( 0, maxNrLines );
  }

  /**
   * [helix] CWDI-650: where a run's own cap stopped taking its lines.
   *
   * @param runChannelId the channel of the run: its top transformation or job
   * @return the number below which the run's cap took (some of) its lines out; 0 when it took none
   */
  public int getRunCapFirstLineNr( String runChannelId ) {
    RunLines lines = runChannelId == null ? null : runs.get( runChannelId );
    return lines == null ? 0 : lines.from;
  }

  /**
   * @return the nrLines
   */
  public int getNrLines() {
    return buffer.size();
  }

  /**
   * Removes all rows for the channel with the specified id
   *
   * @param id the id of the logging channel to remove
   */
  public void removeChannelFromBuffer( String id ) {
    buffer.values().stream().filter( line -> id.equals( getLogChId( line ) ) ).forEach( line -> take( line.getNr() ) );
    tailMap.remove( id );
    runOfChannel.remove( id );

/*    for ( BufferLine line : buffer.values() ) {
      if ( id.equals( getLogChId( line ) ) ) {
        buffer.remove( line.getNr() );
      }
    }*/
  }

  /**
   * [helix] CWDI-646: removes the lines of all these channels in one pass over the buffer, instead of one pass per
   * channel.
   */
  public void removeChannelsFromBuffer( java.util.Collection<String> ids ) {
    if ( ids == null || ids.isEmpty() ) {
      return;
    }
    java.util.Set<String> set = ids instanceof java.util.Set ? (java.util.Set<String>) ids : new java.util.HashSet<>( ids );
    buffer.values().stream().filter( line -> set.contains( getLogChId( line ) ) ).forEach( line -> take( line.getNr() ) );
    for ( String id : set ) {
      tailMap.remove( id );
      runOfChannel.remove( id );
    }
  }

  public int size() {
    return buffer.size();
  }

  public void removeGeneralMessages() {
    for ( BufferLine line : buffer.values() ) {
      if ( isGeneral( getLogChId( line ) ) ) {
        take( line.getNr() );
      }
    }
  }

  /**
   * We should not expose iterator out of the class.
   * Looks like it's only used in tests.
   *
   * Marked deprecated for now.
   * TODO: To be made package-level in future.
   */
  @Deprecated
  @VisibleForTesting
  public Iterator<BufferLine> getBufferIterator() {
    return buffer.values().iterator();
  }

  /**
   * It looks like this method is not used in the project.
   */
  @Deprecated
  public String dump() {
    StringBuilder buf = new StringBuilder( 50000 );
    buffer.forEach( ( k, v ) -> {
      LogMessage message = (LogMessage) v.getEvent().getMessage();
      buf.append( message.getLogChannelId() ).append( "\t" )
        .append( message.getSubject() ).append( "\n" );
    } );
    return buf.toString();

  }

  /**
   * Was used in a pair with {@link #getBufferLinesBefore(long)}.
   *
   * @deprecated in favor of {@link #removeBufferLinesBefore(long)}.
   */
  @Deprecated
  public void removeBufferLines( List<BufferLine> linesToRemove ) {
    linesToRemove.stream().forEach( v -> take( v.getNr() ) );
  }

  /**
   * Was used in a pair with {@link #removeBufferLines(List)}.
   *
   * @deprecated in favor of {@link #removeBufferLinesBefore(long)}.
   */
  @Deprecated
  public List<BufferLine> getBufferLinesBefore( long minTimeBoundary ) {
    return buffer.values().stream().filter( v -> v.getEvent().timeStamp < minTimeBoundary ).collect( Collectors.toList() );
  }

  public void removeBufferLinesBefore( long minTimeBoundary ) {
    buffer.values().stream().filter( v -> v.getEvent().timeStamp < minTimeBoundary ).forEach( v -> {
      if ( take( v.getNr() ) != null ) {
        dropped( v );
      }
    } );
  }

  /**
   * [helix] CWDI-657: sets what hears of each line the buffer drops because it is full or the line is too old (not of
   * lines taken out on purpose, as a channel's). It is called on the thread that logged, and must not block.
   *
   * @param listener the listener, or null for none
   */
  public void setDropListener( java.util.function.Consumer<BufferLine> listener ) {
    this.dropListener = listener;
  }

  private void dropped( BufferLine line ) {
    java.util.function.Consumer<BufferLine> listener = dropListener;
    if ( listener != null ) {
      try {
        listener.accept( line );
      } catch ( RuntimeException e ) {
        // a listener never breaks logging
      }
    }
  }

  public void addLogggingEvent( KettleLoggingEvent event ) {
    UnaryOperator<KettleLoggingEvent> change = filter;
    KettleLoggingEvent loggingEvent = change == null ? event : change.apply( event );
    doAppend( loggingEvent );
    eventListeners.forEach( listener -> listener.eventAdded( loggingEvent ) );
  }

  /**
   * Sets what every log event goes through before it is stored or given to any listener, for example to hide passwords.
   *
   * @param filter returns the event to log; null for none
   */
  public void setFilter( UnaryOperator<KettleLoggingEvent> filter ) {
    this.filter = filter;
  }

  /**
   * @return what log events go through now, or null. There is one filter: whoever sets another one replaces it.
   */
  public UnaryOperator<KettleLoggingEvent> getFilter() {
    return filter;
  }

  public void addLoggingEventListener( KettleLoggingEventListener listener ) {
    eventListeners.add( listener );
  }

  public void removeLoggingEventListener( KettleLoggingEventListener listener ) {
    eventListeners.remove( listener );
  }

  private boolean isGeneral( String logChannelId ) {
    LoggingObjectInterface loggingObject = loggingRegistry.getLoggingObject( logChannelId );
    return loggingObject != null && LoggingObjectType.GENERAL.equals( loggingObject.getObjectType() );
  }

  private static String getLogChId( BufferLine bufferLine ) {
    return ( (LogMessage) bufferLine.getEvent().getMessage() ).getLogChannelId();
  }
}
