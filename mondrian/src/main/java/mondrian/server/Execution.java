/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2002-2005 Julian Hyde
// Copyright (C) 2005-2021 Hitachi Vantara and others
// Copyright (C) 2025 Sergei Semenkov
// All Rights Reserved.
*/
package mondrian.server;

import mondrian.olap.*;
import mondrian.resource.MondrianResource;
import mondrian.rolap.RolapConnection;
import mondrian.rolap.agg.SegmentCacheManager;
import mondrian.server.monitor.*;
import mondrian.util.MDCUtil;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.management.*;
import java.util.*;
import java.util.Map.Entry;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Execution context.
 *
 * <p>
 * Loosely corresponds to a CellSet. A given statement may be executed several times over its lifetime, but at most one
 * execution can be going on at a time.
 * </p>
 *
 * @author jhyde
 */
public class Execution {
  /**
   * Used for MDX logging, allows for a MDX Statement UID.
   */
  private static AtomicLong SEQ = new AtomicLong();

  final StatementImpl statement;

  private static final Logger LOGGER = LogManager.getLogger( Execution.class );

  /**
   * Holds a collection of the SqlStatements which were used by this execution instance. All operations on the map must
   * be synchronized on it.
   */
  private final Map<Locus, java.sql.Statement> statements = new HashMap<Locus, java.sql.Statement>();

  private State state = State.FRESH;

  /**
   * Lock monitor for SQL statements. All operations on {@link Execution#statements} need to be synchronized on this.
   */
  private final Object sqlStateLock = new Object();

  /**
   * This is a lock object to sync on when changing the {@link #state} variable.
   */
  private final Object stateLock = new Object();

  /**
   * If not <code>null</code>, this query was notified that it might cause an OutOfMemoryError.
   */
  private String outOfMemoryMsg;

  private long startTimeMillis;
  private long timeoutTimeMillis;
  private long timeoutIntervalMillis;
  private final QueryTiming queryTiming = new QueryTiming();
  private int phase;
  private int cellCacheHitCount;
  private int cellCacheMissCount;
  private int cellCachePendingCount;
  private int expCacheHitCount;
  private int expCacheMissCount;

  /**
   * Execution id, global within this JVM instance.
   */
  private final long id;

  public static final Execution NONE = new Execution( null, 0 );

  private final MDCUtil mdc = new MDCUtil();

  private final Execution parent;

  /** The client's request this is for, when somebody wants its record (engine .143), or null. */
  private volatile ClientRequest clientRequest = ClientRequest.current();
  /** Whether this executes a client's query, and is not one of the engine's own. */
  private volatile boolean clientQuery;
  /** The segments the query's cells were read from, for its record; only with a request. */
  private java.util.Collection<mondrian.rolap.agg.Segment> usedSegments;

  public Execution( Statement statement, long timeoutIntervalMillis ) {
    Execution parentExec = null;
    if ( !Locus.isEmpty() ) {
      parentExec = Locus.peek().execution;
    }
    this.parent = parentExec;
    this.id = SEQ.getAndIncrement();
    this.statement = (StatementImpl) statement;
    this.timeoutIntervalMillis = timeoutIntervalMillis;
  }

  /**
   * Set the copied mdc into the current MDC. This should be called any time there will be logging in a thread handled
   * by the RolapResultShepherd where original MDC needs to be retrieved
   */
  public void setContextMap() {
    mdc.setContextMap();
  }

  /**
   * Marks the start of an Execution instance. It is called by {@link Statement#start(Execution)} automatically. Users
   * don't need to call this method.
   */
  public void start() {
    assert this.state == State.FRESH;
    this.startTimeMillis = System.currentTimeMillis();
    this.timeoutTimeMillis = timeoutIntervalMillis > 0 ? this.startTimeMillis + timeoutIntervalMillis : 0L;
    this.state = State.RUNNING;
    this.queryTiming.init( this.statement.getProfileHandler() != null );
    fireExecutionStartEvent();
  }

  private String getMdx() {
    final Query query = statement.query;
    return query != null ? Util.unparse( query ) : null;
  }

  public void tracePhase( int hitCount, int missCount, int pendingCount ) {
    final RolapConnection connection = statement.getMondrianConnection();
    final MondrianServer server = connection.getServer();
    final int hitCountInc = hitCount - this.cellCacheHitCount;
    final int missCountInc = missCount - this.cellCacheMissCount;
    final int pendingCountInc = pendingCount - this.cellCachePendingCount;
    server.getMonitor().sendEvent( new ExecutionPhaseEvent( System.currentTimeMillis(), server.getId(), connection
        .getId(), statement.getId(), id, phase, hitCountInc, missCountInc, pendingCountInc ) );
    ++phase;
    this.cellCacheHitCount = hitCount;
    this.cellCacheMissCount = missCount;
    this.cellCachePendingCount = pendingCount;
  }

  /**
   * Cancels the execution instance.
   */
  public void cancel() {
    synchronized ( stateLock ) {
      this.state = State.CANCELED;
      this.cancelSqlStatements();
      if ( parent != null ) {
        parent.cancel();
      }
      fireExecutionEndEvent();
    }
  }

  /**
   * This method will change the state of this execution to {@link State#ERROR} and will set the message to display.
   * Cleanup of the resources used by this execution instance will be performed in the background later on.
   * 
   * @param msg
   *          The message to display to the user, describing the problem encountered with the memory space.
   */
  public final void setOutOfMemory( String msg ) {
    synchronized ( stateLock ) {
      assert msg != null;
      this.outOfMemoryMsg = msg;
      this.state = State.ERROR;
    }
  }

  /**
   * Checks the state of this Execution and throws an exception if something is wrong. This method should be called by
   * the user thread.
   * <p>
   * It won't throw anything if the query has successfully completed.
   * 
   * @throws MondrianException
   *           The exception encountered.
   */
  /** At most this often, the memory threshold and the memory metrics are read (100 ms). */
  private static final long MEMORY_CHECK_NANOS = 100_000_000L;

  /** When they were last read (System.nanoTime), if memoryChecked. */
  private long lastMemoryCheckNanos;
  private boolean memoryChecked;

  public synchronized void checkCancelOrTimeout() throws MondrianException {

//    LOGGER.info(
//            "this.cellCacheHitCount = " + Integer.toString(this.cellCacheHitCount)
//                    + " this.cellCacheMissCount = " + Integer.toString(this.cellCacheMissCount)
//                    + " this.cellCachePendingCount = " + Integer.toString(this.cellCachePendingCount)
//    );

//    if(this.cellCacheHitCount > 1000000) {
//      this.setOutOfMemory(
//              "OutOfMemory. this.cellCacheHitCount reached. 1000000");
//    }
    // Memory is read at most every MEMORY_CHECK_NANOS: two MemoryMXBean reads (heap and non-heap,
    // the latter walking every memory pool) on each call cost the time of a crossjoin step that
    // checks for cancellation per tuple (Wechsler BI01 Kundendashboard, 2026-12-17).
    final long now = System.nanoTime();
    final boolean readMemory = !memoryChecked || now - lastMemoryCheckNanos >= MEMORY_CHECK_NANOS;
    if ( readMemory ) {
      memoryChecked = true;
      lastMemoryCheckNanos = now;
      mondrian.metrics.MemoryMetrics.updateThresholdMemoryMetrics();
    }

    // The MemoryMXBean is looked up only for the message: the lookup on every call (a cell or tuple
    // step) was 2-4 % of query CPU on BI01 (JFR, 2026-12-20).
    final long memoryThreshold = readMemory ? Util.getMemoryThreshold() : 0;
    final long usedMemory = memoryThreshold > 0 ? Util.getUsedMemoryForThreshold() : 0;
    if(memoryThreshold > 0 && usedMemory > memoryThreshold) {
      final MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
      this.setOutOfMemory(
              "OutOfMemory. MemoryThreshold is reached. "
              + "MemoryThreshold = " + Long.toString(memoryThreshold) + " "
              + " usedMemory=" + Long.toString(usedMemory)
              + " HeapMemory: " + memoryMXBean.getHeapMemoryUsage().toString()
              + " NonHeapMemory: " + memoryMXBean.getNonHeapMemoryUsage().toString()
              + " Query: " + this.getMdx()
      );
    }

//    LOGGER.info(
//                    "MemoryThreshold = " + Long.toString(heapMemoryThreshold) + " "
//                    + " usedMemory=" + Long.toString(usedMemory)
//                    + " HeapMemory: " + memoryMXBean.getHeapMemoryUsage().toString()
//                    + " NonHeapMemory: " + memoryMXBean.getNonHeapMemoryUsage().toString()
//    );


    if ( parent != null ) {
      parent.checkCancelOrTimeout();
    }
    boolean needInterrupt = false;
    switch ( this.state ) {
      case CANCELED:
        try {
          if ( Thread.interrupted() ) {
            // Checking the state of the thread will clear the
            // interrupted flag so we can send an event out.
            // After that, we make sure that we set it again
            // so the thread state remains consistent.
            needInterrupt = true;
          }
          fireExecutionEndEvent();
        } finally {
          if ( needInterrupt ) {
            Thread.currentThread().interrupt();
          }
        }
        throw MondrianResource.instance().QueryCanceled.ex();
      case RUNNING:
      case TIMEOUT:
        if ( timeoutTimeMillis > 0 ) {
          long currTime = System.currentTimeMillis();
          if ( currTime > timeoutTimeMillis ) {
            this.state = State.TIMEOUT;
            fireExecutionEndEvent();
            throw MondrianResource.instance().QueryTimeout.ex( timeoutIntervalMillis / 1000 );
          }
        }
        break;
      case ERROR:
        try {
          if ( Thread.interrupted() ) {
            // Checking the state of the thread will clear the
            // interrupted flag so we can send an event out.
            // After that, we make sure that we set it again
            // so the thread state remains consistent.
            needInterrupt = true;
          }
          fireExecutionEndEvent();
        } finally {
          if ( needInterrupt ) {
            Thread.currentThread().interrupt();
          }
        }
        throw new MemoryLimitExceededException( outOfMemoryMsg );
    }
  }

  /**
   * Returns whether this execution is currently in a failed state and will throw an exception as soon as the next check
   * is performed using {@link Execution#checkCancelOrTimeout()}.
   * 
   * @return True or false, depending on the timeout state.
   */
  public boolean isCancelOrTimeout() {
    if ( parent != null && parent.isCancelOrTimeout() ) {
      return true;
    }
    synchronized ( stateLock ) {
      if ( state == State.CANCELED || state == State.ERROR || state == State.TIMEOUT || ( state == State.RUNNING
          && timeoutTimeMillis > 0 && System.currentTimeMillis() > timeoutTimeMillis ) ) {
        return true;
      }
      return false;
    }
  }

  /**
   * Tells whether this execution is done executing.
   */
  public boolean isDone() {
    synchronized ( stateLock ) {
      switch ( this.state ) {
        case CANCELED:
        case DONE:
        case ERROR:
        case TIMEOUT:
          return true;
        default:
          return false;
      }
    }
  }

  /**
   * Called by the RolapResultShepherd when the execution needs to clean all of its resources for whatever reasons,
   * typically when an exception has occurred or the execution has ended. Any currently running SQL statements will be
   * canceled. It should only be called if {@link Execution#isCancelOrTimeout()} returns true.
   *
   * <p>
   * This method doesn't need to be called by a user. It will be called internally by Mondrian when the system is ready
   * to clean the remaining resources.
   *
   * <p>
   * To check if this execution is failed, use {@link Execution#isCancelOrTimeout()} instead.
   */
  public void cancelSqlStatements() {
    if ( parent != null ) {
      parent.cancelSqlStatements();
    }
    synchronized ( sqlStateLock ) {
      for ( Iterator<Entry<Locus, java.sql.Statement>> iterator = statements.entrySet().iterator(); iterator
          .hasNext(); ) {
        // Remove entry from the map before trying to cancel the
        // statement, so that if the cancel throws, we will not try to
        // cancel again. It's possible that we will try to cancel the
        // other statements later.
        final Entry<Locus, java.sql.Statement> entry = iterator.next();
        final java.sql.Statement statement1 = entry.getValue();
        iterator.remove();
        // We only want to cancel the statement, but we can't close it.
        // Some drivers will not notice the interruption flag on their
        // own thread before a considerable time has passed. If we were
        // using a pooling layer, calling close() would make the
        // underlying connection available again, despite the first
        // statement still being processed. Some drivers will fail
        // there. It is therefore important to close and release the
        // resources on the proper thread, namely, the thread which
        // runs the actual statement.
        Util.cancelStatement( statement1 );
      }
      // Also cleanup the segment registrations from the index.
      unregisterSegmentRequests();
    }
  }

  /**
   * Called when query execution has completed. Once query execution has ended, it is not possible to cancel or timeout
   * the query until it starts executing again.
   */
  public void end() {
    synchronized ( stateLock ) {
      queryTiming.done();
      if ( this.state == State.FRESH || this.state == State.RUNNING ) {
        this.state = State.DONE;
      }
      // Clear pointer to pending SQL statements
      statements.clear();
      // Unregister all segments
      unregisterSegmentRequests();
      // Fire up a monitor event.
      fireExecutionEndEvent();
    }
  }

  /**
   * Calls into the SegmentCacheManager and unregisters all the registrations made for this execution on segments form
   * the index.
   */
  public void unregisterSegmentRequests() {
    // We also have to cancel all requests for the current segments.
    final Locus locus = new Locus( this, "Execution.unregisterSegmentRequests", "cleaning up segment registrations" );
    // Engine .129: the manager the query registered with -- its session's, with session caching.
    // This used getCacheMgr(null), always the server's global manager, so with session caching a
    // cancelled or timed-out query never cancelled its segment SQL, and its registrations stayed
    // in the session's index.
    final SegmentCacheManager mgr =
      locus.getServer().getAggregationManager().getExistingCacheMgr( statement.getMondrianConnection() );
    if ( mgr == null ) {
      return;
    }
    try {
      mgr.execute( new SegmentCacheManager.Command<Void>() {
        public Void call() throws Exception {
          mgr.getIndexRegistry().cancelExecutionSegments( Execution.this );
          return null;
        }

        public Locus getLocus() {
          return locus;
        }
      } );
    } catch ( RuntimeException | Error e ) {
      // A session's manager is shut down when the session closes, and then refuses commands; a
      // query ending after that has nothing left to unregister. The global manager never shuts
      // down while queries run, so this did not arise before .129.
      if ( !mgr.isShutDown() ) {
        throw e;
      }
    }
  }

  public final long getStartTime() {
    return startTimeMillis;
  }

  public final mondrian.server.Statement getMondrianStatement() {
    return statement;
  }

  public final QueryTiming getQueryTiming() {
    return queryTiming;
  }

  public ClientRequest getClientRequest() {
    return clientRequest;
  }

  /** Marks a client's query, before it runs. */
  public void startClientQuery( ClientRequest request ) {
    clientRequest = request;
    clientQuery = true;
  }

  /** The id of the client's query this runs for: its own, or that of a parent; -1 without one. */
  public long getClientQueryId() {
    for ( Execution e = this; e != null; e = e.parent ) {
      if ( e.clientQuery ) {
        return e.id;
      }
    }
    return -1;
  }

  public void setUsedSegments( java.util.Collection<mondrian.rolap.agg.Segment> segments ) {
    usedSegments = segments;
  }

  public java.util.Collection<mondrian.rolap.agg.Segment> getUsedSegments() {
    return usedSegments;
  }

  public final long getId() {
    return id;
  }

  public final long getElapsedMillis() {
    return System.currentTimeMillis() - startTimeMillis;
  }

  /**
   * This method is typically called by SqlStatement at construction time. It ties all Statement objects to a particular
   * Execution instance so that we can audit, monitor and gracefully cancel an execution.
   * 
   * @param statement
   *          The statement used by this execution.
   */
  public void registerStatement( Locus locus, java.sql.Statement statement ) {
    synchronized ( sqlStateLock ) {
      synchronized ( stateLock ) {
        if ( state == State.FRESH ) {
          start();
        }
        if ( state == State.RUNNING ) {
          this.statements.put( locus, statement );
        }
      }
    }
  }

  private void fireExecutionEndEvent() {
    final RolapConnection connection = statement.getMondrianConnection();
    final MondrianServer server = connection.getServer();
    server.getMonitor().sendEvent( new ExecutionEndEvent( this.startTimeMillis, server.getId(), connection.getId(),
        this.statement.getId(), this.id, this.phase, this.state, this.cellCacheHitCount, this.cellCacheMissCount,
        this.cellCachePendingCount, expCacheHitCount, expCacheMissCount ) );
  }

  private void fireExecutionStartEvent() {
    final RolapConnection connection = statement.getMondrianConnection();
    final MondrianServer server = connection.getServer();
    server.getMonitor().sendEvent( new ExecutionStartEvent( startTimeMillis, server.getId(), connection.getId(),
        statement.getId(), id, getMdx() ) );
  }

  public void setCellCacheHitCount( int cellCacheHitCount ) {
    this.cellCacheHitCount = cellCacheHitCount;
  }

  public void setCellCacheMissCount( int cellCacheMissCount ) {
    this.cellCacheMissCount = cellCacheMissCount;
  }

  public void setCellCachePendingCount( int cellCachePendingCount ) {
    this.cellCachePendingCount = cellCachePendingCount;
  }

  public void setExpCacheCounts( int hitCount, int missCount ) {
    this.expCacheHitCount = hitCount;
    this.expCacheMissCount = missCount;
  }

  /**
   * Enumeration of the states of an Execution instance.
   */
  public enum State {
    /**
     * Identifies the state in which an execution is before it has started resolving the query. This doesn't mean that
     * there are no current SQL statements already beeing executed.
     */
    FRESH, RUNNING, ERROR, CANCELED, TIMEOUT, DONE,
  }

  public int getCellCacheHitCount() {
    return cellCacheHitCount;
  }

  public int getCellCacheMissCount() {
    return cellCacheMissCount;
  }

  public int getCellCachePendingCount() {
    return cellCachePendingCount;
  }

  public int getExpCacheHitCount() {
    return expCacheHitCount;
  }

  public int getExpCacheMissCount() {
    return expCacheMissCount;
  }
}

// End Execution.java
