/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One query (MDX or DAX) a client sent to eMondrian, as its shape and its cost (engine .143; see
 * {@link WorkloadListener#queryFinished}). {@link WorkloadRecord} is the level below: the SQL
 * statements the engine sent to answer it, linked by the execution id together with
 * {@link #getServerRun()}, since execution ids start again with every start of the server.
 *
 * <p>No data values, no query text and no user name: a filter is its level and a number of values.
 * The session id and the role are passed as they are; the listener decides what to keep (the
 * workload module keeps hashes). Plain data, immutable once built.
 */
public final class QueryRecord {

  /** A level the query's cells are at, and how it is restricted. */
  public static final class Level {
    private final String name;
    private final int valueCount;

    /**
     * @param name       unique name of the level, or the column's expression when it is no level's key
     * @param valueCount as {@link WorkloadRecord.Column#getValueCount()}: -1 all, n a list, -2 a condition.
     *                   Of the segment the cells came from: a segment in the cache can hold more values
     *                   than this query asked for
     */
    public Level( String name, int valueCount ) {
      this.name = name;
      this.valueCount = valueCount;
    }

    public String getName() {
      return name;
    }

    public int getValueCount() {
      return valueCount;
    }
  }

  /** Cells of one granularity: the levels, the stored measures read there, and other filters. */
  public static final class Shape {
    private final String cube;
    private final String factTable;
    private final List<Level> levels;
    private final List<String> measures;
    private final int compoundFilters;
    private final boolean subselect;

    public Shape(
      String cube, String factTable, List<Level> levels, List<String> measures, int compoundFilters,
      boolean subselect ) {
      this.cube = cube;
      this.factTable = factTable;
      this.levels = Collections.unmodifiableList( new ArrayList<>( levels ) );
      this.measures = Collections.unmodifiableList( new ArrayList<>( measures ) );
      this.compoundFilters = compoundFilters;
      this.subselect = subselect;
    }

    /** The cube the measures belong to (for a virtual cube, the one behind it). */
    public String getCube() {
      return cube;
    }

    public String getFactTable() {
      return factTable;
    }

    public List<Level> getLevels() {
      return levels;
    }

    public List<String> getMeasures() {
      return measures;
    }

    /** Number of filters over several columns or tuples (a slicer with a set). */
    public int getCompoundFilters() {
      return compoundFilters;
    }

    /** Whether a subselect (FROM (SELECT ...), how Power BI and Excel filter) restricts the cells. */
    public boolean isSubselect() {
      return subselect;
    }
  }

  private final Builder b;

  private QueryRecord( Builder b ) {
    this.b = b;
  }

  /** When the query's execution started, epoch milliseconds. */
  public long getStartMillis() {
    return b.startMillis;
  }

  /** Unique per start of the server. */
  public String getServerRun() {
    return b.serverRun;
  }

  /** The request the query came in; a request can hold several queries. */
  public String getRequestId() {
    return b.requestId;
  }

  public String getExecutionId() {
    return b.executionId;
  }

  public String getStatementId() {
    return b.statementId;
  }

  /** The OpenTelemetry trace id, or null when tracing is off. */
  public String getTraceId() {
    return b.traceId;
  }

  public String getCatalog() {
    return b.catalog;
  }

  public String getSchema() {
    return b.schema;
  }

  public String getSchemaChecksum() {
    return b.schemaChecksum;
  }

  public String getCube() {
    return b.cube;
  }

  /** xmla, mcp or rest; null for a query of a program that embeds the engine. */
  public String getApi() {
    return b.api;
  }

  /** The client program as it names itself (User-Agent, MCP clientInfo), or null. */
  public String getClient() {
    return b.client;
  }

  /** The application name XML/A clients send (SspropInitAppName), or null. */
  public String getApplication() {
    return b.application;
  }

  public List<Shape> getShapes() {
    return b.shapes;
  }

  /** Shapes left out because there were too many. */
  public int getMoreShapes() {
    return b.moreShapes;
  }

  /** Evaluating the query, milliseconds, without parsing and without writing the answer. */
  public long getExecuteMillis() {
    return b.executeMillis;
  }

  /** The whole request, from its arrival until its answer was written; -1 when not known. */
  public long getRequestMillis() {
    return b.requestMillis;
  }

  /** Cells of the result, -1 when it failed. */
  public long getCells() {
    return b.cells;
  }

  /** Cell lookups the cache could not answer, over all passes; 0 = every cell came from the cache. */
  public int getCellMisses() {
    return b.cellMisses;
  }

  /** SQL statements this query sent, member reads included. */
  public int getSqlCount() {
    return b.sqlCount;
  }

  /** Their time added up, milliseconds; they run in parallel, so it can exceed the query's time. */
  public long getSqlMillis() {
    return b.sqlMillis;
  }

  /** SQL of the same request outside its queries: loading the schema, finding members, parsing. */
  public int getOtherSqlCount() {
    return b.otherSqlCount;
  }

  public long getOtherSqlMillis() {
    return b.otherSqlMillis;
  }

  /** Answered without the database: no cell missed and no SQL sent by the query. */
  public boolean isFromCache() {
    return b.failure == null && b.cellMisses == 0 && b.sqlCount == 0;
  }

  /** The exception's class when the query failed or was cancelled, or null; never a message. */
  public String getFailure() {
    return b.failure;
  }

  /** The XML/A or MCP session id from the connection, or null. */
  public String getSessionId() {
    return b.sessionId;
  }

  public String getRole() {
    return b.role;
  }

  /** Builds a record; used by the engine. */
  public static final class Builder {
    private long startMillis;
    private String serverRun;
    private String requestId;
    private String executionId;
    private String statementId;
    private String traceId;
    private String catalog;
    private String schema;
    private String schemaChecksum;
    private String cube;
    private String api;
    private String client;
    private String application;
    private List<Shape> shapes = Collections.emptyList();
    private int moreShapes;
    private long executeMillis;
    private long requestMillis = -1;
    private long cells = -1;
    private int cellMisses;
    private int sqlCount;
    private long sqlMillis;
    private int otherSqlCount;
    private long otherSqlMillis;
    private String failure;
    private String sessionId;
    private String role;

    public Builder start( long v ) {
      startMillis = v;
      return this;
    }

    public Builder ids( String serverRun, String requestId, String executionId, String statementId, String traceId ) {
      this.serverRun = serverRun;
      this.requestId = requestId;
      this.executionId = executionId;
      this.statementId = statementId;
      this.traceId = traceId;
      return this;
    }

    public Builder model( String catalog, String schema, String schemaChecksum, String cube ) {
      this.catalog = catalog;
      this.schema = schema;
      this.schemaChecksum = schemaChecksum;
      this.cube = cube;
      return this;
    }

    public Builder client( String api, String client, String application ) {
      this.api = api;
      this.client = client;
      this.application = application;
      return this;
    }

    public Builder shapes( List<Shape> v, int more ) {
      shapes = Collections.unmodifiableList( new ArrayList<>( v ) );
      moreShapes = more;
      return this;
    }

    public Builder executeMillis( long v ) {
      executeMillis = v;
      return this;
    }

    public Builder requestMillis( long v ) {
      requestMillis = v;
      return this;
    }

    public Builder cells( long v, int misses ) {
      cells = v;
      cellMisses = misses;
      return this;
    }

    public Builder sql( int count, long millis ) {
      sqlCount = count;
      sqlMillis = millis;
      return this;
    }

    public Builder otherSql( int count, long millis ) {
      otherSqlCount = count;
      otherSqlMillis = millis;
      return this;
    }

    public Builder failure( String v ) {
      failure = v;
      return this;
    }

    public Builder caller( String sessionId, String role ) {
      this.sessionId = sessionId;
      this.role = role;
      return this;
    }

    /** The builder must not be used after this. */
    public QueryRecord build() {
      return new QueryRecord( this );
    }
  }
}

// End QueryRecord.java
