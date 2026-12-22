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
package org.pentaho.di.shared;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import org.pentaho.di.cluster.ClusterSchema;
import org.pentaho.di.cluster.ClusterSchemaManagementInterface.SlaveServersSupplier;
import org.pentaho.di.cluster.ClusterSchemaManager;
import org.pentaho.di.cluster.SlaveServer;
import org.pentaho.di.cluster.SlaveServerManager;
import org.pentaho.di.core.Const;
import org.pentaho.di.core.KettleClientEnvironment;
import org.pentaho.di.core.database.DatabaseMeta;
import org.pentaho.di.partition.PartitionSchema;
import org.pentaho.di.partition.PartitionSchemaManager;
import org.pentaho.di.trans.steps.loadsave.MemoryRepository;
import org.pentaho.di.trans.steps.loadsave.MemoryRepositoryExtended;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CWDI-342: several threads using the shared object managers of one repository (for example parallel downloads of
 * transformations by one user) must not deadlock.
 * <p>
 * The first two tests force the interleaving that deadlocked on the server, so they hang (and fail on the timeout)
 * without the fixed lock order. The last test runs a mixed load from several threads.
 */
public class SharedObjectsManagerLockOrderTest {

  private static final long TIMEOUT_SECONDS = 20;

  private final List<Thread> started = new ArrayList<>();

  @BeforeClass
  public static void init() throws Exception {
    KettleClientEnvironment.init();
  }

  @After
  public void stopThreads() {
    // Threads left over from a failed run are deadlocked; they are daemons, so they do not keep the JVM alive.
    started.forEach( Thread::interrupt );
  }

  /**
   * Thread A loads cluster schemas: it holds the cluster schema manager and the SharedObjectsIO lock and then asks the
   * slave server manager for the slave servers. Thread B asks the slave server manager directly at the same moment.
   * This is the pair of threads from the server's thread dump.
   */
  @Test
  public void clusterAndSlaveManagersDoNotDeadlock() throws Exception {
    MemoryRepositoryExtended repository = repositoryWithClusterSchema( new MemoryRepositoryExtended() );
    AtomicReference<SlaveServerManager> slaveRef = new AtomicReference<>();
    RepositorySharedObjectsIO io = new RepositorySharedObjectsIO( repository, () -> slaveRef.get().getAll() );
    SlaveServerManager slaves = new SlaveServerManager( SlaveServerManager.SLAVESERVER_TYPE, io ) { };
    slaveRef.set( slaves );

    PausingSupplier pause = new PausingSupplier( slaves::getAll );
    ClusterSchemaManager clusters = new ClusterSchemaManager( io, pause ) { };

    AtomicReference<List<ClusterSchema>> clusterResult = new AtomicReference<>();
    AtomicReference<List<SlaveServer>> slaveResult = new AtomicReference<>();
    AtomicReference<Throwable> error = new AtomicReference<>();

    Thread a = start( "cwdi342-cluster", () -> clusterResult.set( clusters.getAll() ), error );
    pause.awaitPaused();
    Thread b = start( "cwdi342-slave", () -> slaveResult.set( slaves.getAll() ), error );
    awaitBlocked( b );
    pause.release();

    joinOrFail( a, b );
    assertNull( String.valueOf( error.get() ), error.get() );
    assertEquals( 1, clusterResult.get().size() );
    assertEquals( 1, clusterResult.get().get( 0 ).getSlaveServers().size() );
    assertEquals( 1, slaveResult.get().size() );
  }

  /**
   * Thread A reads cluster schemas straight from a RepositorySharedObjectsIO over a plain repository, which calls the
   * slave server supplier while holding the IO's cache lock. Thread B asks the slave server manager at the same
   * moment, which takes the IO lock and then needs the cache lock.
   */
  @Test
  public void repositorySharedObjectsIODoesNotDeadlockWithSlaveManager() throws Exception {
    MemoryRepository repository = repositoryWithClusterSchema( new MemoryRepository() );
    AtomicReference<SlaveServerManager> slaveRef = new AtomicReference<>();
    PausingSupplier pause = new PausingSupplier( () -> slaveRef.get().getAll() );
    RepositorySharedObjectsIO io = new RepositorySharedObjectsIO( repository, pause );
    SlaveServerManager slaves = new SlaveServerManager( SlaveServerManager.SLAVESERVER_TYPE, io ) { };
    slaveRef.set( slaves );

    AtomicReference<Throwable> error = new AtomicReference<>();
    AtomicReference<Integer> clusterCount = new AtomicReference<>();

    Thread a = start( "cwdi342-io",
      () -> clusterCount.set( io.getSharedObjects( ClusterSchemaManager.CLUSTERSCHEMA_TYPE ).size() ), error );
    pause.awaitPaused();
    Thread b = start( "cwdi342-slave", slaves::getAll, error );
    awaitBlocked( b );
    pause.release();

    joinOrFail( a, b );
    assertNull( String.valueOf( error.get() ), error.get() );
    assertEquals( Integer.valueOf( 1 ), clusterCount.get() );
  }

  /**
   * Several threads load and reset the managers of one repository at the same time, as parallel downloads, exports
   * and scheduled runs for one user do.
   */
  @Test
  public void parallelLoadsFinish() throws Exception {
    MemoryRepositoryExtended repository = repositoryWithClusterSchema( new MemoryRepositoryExtended() );
    repository.save( new PartitionSchema( "p1", Collections.singletonList( "x" ) ), Const.VERSION_COMMENT_INITIAL_VERSION,
      null );
    AtomicReference<SlaveServerManager> slaveRef = new AtomicReference<>();
    RepositorySharedObjectsIO io = new RepositorySharedObjectsIO( repository, () -> slaveRef.get().getAll() );
    SlaveServerManager slaves = new SlaveServerManager( SlaveServerManager.SLAVESERVER_TYPE, io ) { };
    slaveRef.set( slaves );
    ClusterSchemaManager clusters = new ClusterSchemaManager( io, slaves::getAll ) { };
    PartitionSchemaManager partitions = new PartitionSchemaManager( PartitionSchemaManager.PARTITIONSCHEMA_TYPE, io ) { };
    DatabaseConnectionManager databases = new DatabaseConnectionManager( io ) { };

    int threads = 8;
    int rounds = 300;
    CountDownLatch go = new CountDownLatch( 1 );
    AtomicReference<Throwable> error = new AtomicReference<>();
    Thread[] workers = new Thread[ threads ];
    for ( int t = 0; t < threads; t++ ) {
      int id = t;
      workers[ t ] = start( "cwdi342-worker-" + t, () -> {
        go.await();
        for ( int i = 0; i < rounds; i++ ) {
          switch ( ( i + id ) % 6 ) {
            case 0:
              assertEquals( 1, clusters.getAll().size() );
              break;
            case 1:
              assertEquals( 1, slaves.getAll().size() );
              break;
            case 2:
              clusters.get( "c1" );
              partitions.getAll();
              break;
            case 3:
              databases.getAll();
              slaves.get( "s1" );
              break;
            case 4:
              clusters.reset();
              slaves.reset();
              break;
            default:
              io.clearCache();
              break;
          }
        }
      }, error );
    }
    go.countDown();

    joinOrFail( workers );
    assertNull( String.valueOf( error.get() ), error.get() );
  }

  private static <R extends MemoryRepository> R repositoryWithClusterSchema( R repository ) throws Exception {
    SlaveServer slave = new SlaveServer( "s1", "localhost", "8081", "user", "pass" );
    repository.save( slave, Const.VERSION_COMMENT_INITIAL_VERSION, null );
    ClusterSchema cluster = new ClusterSchema( "c1", Collections.singletonList( slave ) );
    repository.save( cluster, Const.VERSION_COMMENT_INITIAL_VERSION, null );
    // touch DatabaseMeta so the class is loaded outside of the timed part
    new DatabaseMeta();
    return repository;
  }

  /**
   * A slave server supplier that stops on its first call until the test releases it.
   */
  private static class PausingSupplier implements SlaveServersSupplier {
    private final SlaveServersSupplier delegate;
    private final AtomicBoolean first = new AtomicBoolean( true );
    private final CountDownLatch paused = new CountDownLatch( 1 );
    private final CountDownLatch released = new CountDownLatch( 1 );

    PausingSupplier( SlaveServersSupplier delegate ) {
      this.delegate = delegate;
    }

    @Override
    public List<SlaveServer> get() throws org.pentaho.di.core.exception.KettleException {
      if ( first.getAndSet( false ) ) {
        paused.countDown();
        try {
          released.await();
        } catch ( InterruptedException e ) {
          Thread.currentThread().interrupt();
        }
      }
      return delegate.get();
    }

    void awaitPaused() throws InterruptedException {
      assertTrue( "the first thread never reached the slave server supplier",
        paused.await( TIMEOUT_SECONDS, TimeUnit.SECONDS ) );
    }

    void release() {
      released.countDown();
    }
  }

  private interface Work {
    void run() throws Exception;
  }

  private Thread start( String name, Work work, AtomicReference<Throwable> error ) {
    Thread thread = new Thread( () -> {
      try {
        work.run();
      } catch ( Throwable e ) {
        error.compareAndSet( null, e );
      }
    }, name );
    thread.setDaemon( true );
    started.add( thread );
    thread.start();
    return thread;
  }

  /**
   * Waits until the thread is blocked on a lock or a monitor, so the second thread is inside the managers before the
   * first one goes on.
   */
  private static void awaitBlocked( Thread thread ) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( TIMEOUT_SECONDS );
    while ( System.nanoTime() < deadline ) {
      Thread.State state = thread.getState();
      if ( state == Thread.State.BLOCKED || state == Thread.State.WAITING ) {
        return;
      }
      if ( state == Thread.State.TERMINATED ) {
        fail( thread.getName() + " finished while the first thread held the shared objects lock" );
      }
      Thread.sleep( 5 );
    }
    fail( thread.getName() + " never blocked" );
  }

  private static void joinOrFail( Thread... threads ) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos( TIMEOUT_SECONDS );
    for ( Thread thread : threads ) {
      long left = TimeUnit.NANOSECONDS.toMillis( deadline - System.nanoTime() );
      thread.join( Math.max( 1, left ) );
    }
    StringBuilder stuck = new StringBuilder();
    for ( Thread thread : threads ) {
      if ( thread.isAlive() ) {
        stuck.append( thread.getName() ).append( ' ' );
      }
    }
    if ( stuck.length() > 0 ) {
      fail( "threads did not finish within " + TIMEOUT_SECONDS + " s: " + stuck + "\n" + deadlockReport() );
    }
  }

  private static String deadlockReport() {
    ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    long[] ids = bean.findDeadlockedThreads();
    if ( ids == null ) {
      return "no Java-level deadlock found";
    }
    StringBuilder report = new StringBuilder( "Java-level deadlock:\n" );
    for ( ThreadInfo info : bean.getThreadInfo( ids, true, true ) ) {
      report.append( info );
    }
    return report.toString();
  }
}
