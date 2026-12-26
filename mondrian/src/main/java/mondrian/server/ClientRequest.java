/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.server;

import mondrian.spi.QueryRecord;
import mondrian.spi.WorkloadListener;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One request of a client (engine .143): who asked, how long until the answer was written, and which
 * SQL ran for it, for the {@link QueryRecord}s of the queries in it. XML/A, MCP and REST open one on
 * the request's thread around everything they do for it; a query without one gets its own.
 *
 * <p>The records are sent when the request is closed <em>and</em> its last SQL statement has ended,
 * whichever comes later: a segment hands its cells to the query before its statement closes, so the
 * answer can be out first, and a record sent then would miss that statement.
 *
 * <p>Costs nothing without a listener that wants queries: {@link #open} returns a request that does
 * nothing. Never throws.
 */
public final class ClientRequest implements AutoCloseable {
  /** Unique per start of the server: execution ids start again with it. */
  public static final String SERVER_RUN = UUID.randomUUID().toString().substring( 0, 8 );

  private static final ThreadLocal<ClientRequest> CURRENT = new ThreadLocal<>();
  private static final AtomicLong SEQ = new AtomicLong();
  private static final ClientRequest NOTHING = new ClientRequest( null, null, null );

  private final WorkloadListener listener;
  private final String api;
  private final String client;
  private final String id;
  private final long startNanos = System.nanoTime();
  private ClientRequest previous;

  // Below: guarded by this.
  private String application;
  /** What is still going on: the request itself, and every SQL statement running. */
  private int open = 1;
  private boolean closed;
  private long requestMillis = -1;
  /** Finished queries, by execution id. */
  private final Map<Long, QueryRecord.Builder> queries = new LinkedHashMap<>();
  /** SQL count and milliseconds by the query's execution id; -1 for SQL outside the queries. */
  private final Map<Long, long[]> sql = new LinkedHashMap<>();

  private ClientRequest( WorkloadListener listener, String api, String client ) {
    this.listener = listener;
    this.api = api;
    this.client = client;
    this.id = listener == null ? null : String.valueOf( SEQ.incrementAndGet() );
  }

  /**
   * Opens the request of this thread; close it on the same thread when the answer is written.
   *
   * @param api    xmla, mcp or rest
   * @param client the client program as it names itself, or null
   */
  public static ClientRequest open( String api, String client ) {
    final WorkloadListener listener = Workload.activeForQueries();
    if ( listener == null ) {
      return NOTHING;
    }
    final ClientRequest request = new ClientRequest( listener, api, clean( client ) );
    request.previous = CURRENT.get();
    CURRENT.set( request );
    return request;
  }

  /** The request this thread works for, or null. */
  public static ClientRequest current() {
    return CURRENT.get();
  }

  /** The application name the client sent with the request; nothing without an open request. */
  public static void application( String name ) {
    final ClientRequest request = CURRENT.get();
    if ( request != null ) {
      synchronized ( request ) {
        request.application = clean( name );
      }
    }
  }

  /** For a query outside any request; null when nobody wants its record. */
  public static ClientRequest forOneQuery() {
    final WorkloadListener listener = Workload.activeForQueries();
    return listener == null ? null : new ClientRequest( listener, null, null );
  }

  /**
   * Makes this the current request of a thread that works for it, a query's; returns the one before,
   * for {@link #leave}.
   */
  public ClientRequest enter() {
    final ClientRequest before = CURRENT.get();
    CURRENT.set( this );
    return before;
  }

  public static void leave( ClientRequest before ) {
    if ( before == null ) {
      CURRENT.remove();
    } else {
      CURRENT.set( before );
    }
  }

  public String getId() {
    return id;
  }

  public synchronized void sqlStarted() {
    open++;
  }

  /** @param query the execution id of the query the statement was for, or -1 */
  public void sqlFinished( long query, long millis ) {
    synchronized ( this ) {
      final long[] s = sql.computeIfAbsent( query, k -> new long[ 2 ] );
      s[ 0 ]++;
      s[ 1 ] += Math.max( 0, millis );
    }
    done();
  }

  /** A query of this request has ended; its record goes out with the request. */
  public synchronized void queryFinished( long execution, QueryRecord.Builder record ) {
    queries.put( execution, record );
  }

  /** The answer is written. */
  @Override
  public void close() {
    if ( listener == null ) {
      return;
    }
    synchronized ( this ) {
      if ( closed ) {
        return;
      }
      closed = true;
      if ( api != null ) {
        requestMillis = ( System.nanoTime() - startNanos ) / 1000000;
      }
    }
    if ( CURRENT.get() == this ) {
      leave( previous );
    }
    done();
  }

  private void done() {
    final List<QueryRecord> records = new ArrayList<>();
    synchronized ( this ) {
      if ( --open > 0 || queries.isEmpty() ) {
        return;
      }
      int otherCount = 0;
      long otherMillis = 0;
      for ( Map.Entry<Long, long[]> s : sql.entrySet() ) {
        if ( !queries.containsKey( s.getKey() ) ) {
          otherCount += s.getValue()[ 0 ];
          otherMillis += s.getValue()[ 1 ];
        }
      }
      for ( Map.Entry<Long, QueryRecord.Builder> q : queries.entrySet() ) {
        final long[] s = sql.getOrDefault( q.getKey(), new long[ 2 ] );
        records.add(
          q.getValue()
            .client( api, client, application )
            .requestMillis( requestMillis )
            .sql( (int) s[ 0 ], s[ 1 ] )
            .otherSql( otherCount, otherMillis )
            .build() );
      }
      queries.clear();
    }
    for ( QueryRecord record : records ) {
      Workload.emit( listener, record );
    }
  }

  /** A client's own words: one line, not too long. */
  private static String clean( String s ) {
    if ( s == null || s.isBlank() ) {
      return null;
    }
    final String line = s.trim().replaceAll( "\\p{Cntrl}", " " );
    return line.length() > 120 ? line.substring( 0, 120 ) : line;
  }
}

// End ClientRequest.java
