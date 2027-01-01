/* SPDX-FileCopyrightText: 2027 CrossWalk Data
 * SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary */

package org.pentaho.di.core.logging;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * CWDI-650: what an appended line costs, with and without {@code KETTLE_MAX_LOG_LINES_PER_RUN}. Not a test (surefire
 * skips it); run by hand:
 * <pre>java -cp core/target/classes:core/target/test-classes:$(deps) org.pentaho.di.core.logging.PerRunLogCapBenchmark [perRunCap [sharedCap]]</pre>
 * Four runs of a job, an entry, a transformation and two steps each log into a buffer with a shared cap (default
 * 50,000 lines, a worker's cap), from one thread and from four. It prints the best of ten rounds in nanoseconds per
 * line.
 */
public class PerRunLogCapBenchmark {

  private static final int LINES = 1_000_000;

  public static void main( String[] args ) throws Exception {
    int perRun = args.length > 0 ? Integer.parseInt( args[0] ) : 0;
    int shared = args.length > 1 ? Integer.parseInt( args[1] ) : 50_000;
    KettleLogStore.init();
    LoggingRegistry registry = LoggingRegistry.getInstance();
    List<KettleLoggingEvent> events = new ArrayList<>();
    for ( int r = 0; r < 4; r++ ) {
      String job = registry.registerLoggingSource( new SimpleLoggingObject( "job" + r, LoggingObjectType.JOB, null ) );
      String entry = registry.registerLoggingSource(
        new SimpleLoggingObject( "entry", LoggingObjectType.JOBENTRY, registry.getLoggingObject( job ) ) );
      String trans = registry.registerLoggingSource(
        new SimpleLoggingObject( "trans", LoggingObjectType.TRANS, registry.getLoggingObject( entry ) ) );
      for ( String id : new String[] { job, entry, trans,
        registry.registerLoggingSource( new SimpleLoggingObject( "a", LoggingObjectType.STEP, registry.getLoggingObject( trans ) ) ),
        registry.registerLoggingSource( new SimpleLoggingObject( "b", LoggingObjectType.STEP, registry.getLoggingObject( trans ) ) ) } ) {
        events.add( new KettleLoggingEvent( new LogMessage( "a line of a run", id, LogLevel.BASIC ), 0L, LogLevel.BASIC ) );
      }
    }
    KettleLoggingEvent[] all = events.toArray( new KettleLoggingEvent[ 0 ] );

    for ( int threads : new int[] { 1, 4 } ) {
      double best = Double.MAX_VALUE;
      for ( int round = 0; round < 13; round++ ) {
        LoggingBuffer buffer = new LoggingBuffer( shared );
        buffer.setMaxNrLinesPerRun( perRun );
        double ns = run( buffer, all, threads );
        if ( round >= 3 ) { // the first rounds warm up
          best = Math.min( best, ns );
        }
      }
      System.out.printf( "perRun=%d shared=%d threads=%d: %.1f ns per line%n", perRun, shared, threads, best );
    }
  }

  private static double run( LoggingBuffer buffer, KettleLoggingEvent[] events, int threads ) throws Exception {
    CountDownLatch go = new CountDownLatch( 1 );
    CountDownLatch done = new CountDownLatch( threads );
    AtomicLong sink = new AtomicLong();
    for ( int t = 0; t < threads; t++ ) {
      final int offset = t;
      new Thread( () -> {
        try {
          go.await();
          int n = LINES / threads;
          for ( int i = 0; i < n; i++ ) {
            buffer.addLogggingEvent( events[ ( i + offset * 5 ) % events.length ] );
          }
          sink.addAndGet( n );
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
        } finally {
          done.countDown();
        }
      } ).start();
    }
    long start = System.nanoTime();
    go.countDown();
    done.await();
    return ( System.nanoTime() - start ) / (double) sink.get();
  }
}
