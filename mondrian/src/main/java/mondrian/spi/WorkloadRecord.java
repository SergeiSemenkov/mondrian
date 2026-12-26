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
 * One SQL statement the engine sent to a database, as its shape and its cost (engine .125; see
 * {@link WorkloadListener}). Built by the engine from its own star model, not by parsing the SQL,
 * so the shape is the same whatever the database; the dialect-specific parts (column expressions,
 * timings) say which dialect they belong to.
 *
 * <p>No data values: a filter is its column and the number of values, never the values. The SQL
 * text, the session id and the role are passed as they are; the listener decides what to keep
 * (the workload module keeps hashes).
 *
 * <p>Plain data: strings, numbers and lists of the two nested classes, so the module depends on
 * nothing else in the engine. Immutable once built.
 */
public final class WorkloadRecord {

  /** What the statement was for. */
  public enum Kind {
    /** Cell values for a segment: fact table, grouped columns, measures. */
    SEGMENT,
    /** Members of one or more levels. */
    TUPLES,
    /** Drill-through rows. */
    DRILL_THROUGH,
    /** Anything else (schema checks, approximate counts, ...). */
    OTHER
  }

  /** A column the statement grouped or filtered by. */
  public static final class Column {
    private final String level;
    private final String table;
    private final String tableName;
    private final String expression;
    private final String join;
    private final int valueCount;

    /**
     * @param level      unique name of the cube level the column is the key of, or null
     * @param table      the table's alias in the star
     * @param tableName  the physical table (schema.table as written in the schema), or null for a view
     * @param expression the column as the dialect writes it in the SQL
     * @param join       for a column of a dimension table, the fact table's column the dimension
     *                   joins on (in the dialect's SQL); null for a column of the fact table
     * @param valueCount number of values the statement restricts the column to; -1 for all values
     */
    public Column(
      String level, String table, String tableName, String expression, String join, int valueCount ) {
      this.level = level;
      this.table = table;
      this.tableName = tableName;
      this.expression = expression;
      this.join = join;
      this.valueCount = valueCount;
    }

    public String getLevel() {
      return level;
    }

    public String getTable() {
      return table;
    }

    public String getTableName() {
      return tableName;
    }

    public String getExpression() {
      return expression;
    }

    public String getJoin() {
      return join;
    }

    public int getValueCount() {
      return valueCount;
    }
  }

  /** A measure a segment statement computed. */
  public static final class Measure {
    private final String name;
    private final String aggregator;
    private final String aggregatorImplementation;
    private final String expression;

    /**
     * @param name                     the measure's name in its cube
     * @param aggregator               the aggregator (sum, count, min, max, avg, distinct-count, ...)
     * @param aggregatorImplementation the schema's aggregatorImplementation (e.g. MEASURE on
     *                                 Databricks metric views), or null
     * @param expression               the measure's column or expression in the dialect, or null
     *                                 for count(*)
     */
    public Measure( String name, String aggregator, String aggregatorImplementation, String expression ) {
      this.name = name;
      this.aggregator = aggregator;
      this.aggregatorImplementation = aggregatorImplementation;
      this.expression = expression;
    }

    public String getName() {
      return name;
    }

    public String getAggregator() {
      return aggregator;
    }

    public String getAggregatorImplementation() {
      return aggregatorImplementation;
    }

    public String getExpression() {
      return expression;
    }
  }

  private final Kind kind;
  private final long startMillis;
  private final long sqlId;
  private final String component;
  private final String executionId;
  private final String queryExecutionId;
  private final String requestId;
  private final String serverRun;
  private final String statementId;
  private final String traceId;
  private final String catalog;
  private final String schema;
  private final String schemaChecksum;
  private final String cube;
  private final String dialect;
  private final String factTable;
  private final String factTableName;
  private final String aggregateTable;
  private final List<Column> columns;
  private final List<Measure> measures;
  private final List<String> levels;
  private final int groupingSets;
  private final int compoundPredicates;
  private final int cellRequests;
  private final int rows;
  private final long executeMillis;
  private final long totalMillis;
  private final String failure;
  private final String failureSqlState;
  private final int failureErrorCode;
  private final String failureCause;
  private final String sessionId;
  private final String role;
  private final String sql;

  private WorkloadRecord( Builder b ) {
    this.kind = b.kind;
    this.startMillis = b.startMillis;
    this.sqlId = b.sqlId;
    this.component = b.component;
    this.executionId = b.executionId;
    this.queryExecutionId = b.queryExecutionId;
    this.requestId = b.requestId;
    this.serverRun = b.serverRun;
    this.statementId = b.statementId;
    this.traceId = b.traceId;
    this.catalog = b.catalog;
    this.schema = b.schema;
    this.schemaChecksum = b.schemaChecksum;
    this.cube = b.cube;
    this.dialect = b.dialect;
    this.factTable = b.factTable;
    this.factTableName = b.factTableName;
    this.aggregateTable = b.aggregateTable;
    this.columns = Collections.unmodifiableList( new ArrayList<>( b.columns ) );
    this.measures = Collections.unmodifiableList( new ArrayList<>( b.measures ) );
    this.levels = Collections.unmodifiableList( new ArrayList<>( b.levels ) );
    this.groupingSets = b.groupingSets;
    this.compoundPredicates = b.compoundPredicates;
    this.cellRequests = b.cellRequests;
    this.rows = b.rows;
    this.executeMillis = b.executeMillis;
    this.totalMillis = b.totalMillis;
    this.failure = b.failure;
    this.failureSqlState = b.failureSqlState;
    this.failureErrorCode = b.failureErrorCode;
    this.failureCause = b.failureCause;
    this.sessionId = b.sessionId;
    this.role = b.role;
    this.sql = b.sql;
  }

  public Kind getKind() {
    return kind;
  }

  /** When the statement started, epoch milliseconds. */
  public long getStartMillis() {
    return startMillis;
  }

  /** The statement's id in mondrian-sql.log. */
  public long getSqlId() {
    return sqlId;
  }

  /** The engine component that sent it (e.g. Segment.load, SqlTupleReader.readTuples). */
  public String getComponent() {
    return component;
  }

  /** The MDX execution the statement belongs to, or null. */
  public String getExecutionId() {
    return executionId;
  }

  /**
   * The execution of the client's query the statement was sent for ({@link QueryRecord#getExecutionId}):
   * mostly {@link #getExecutionId()}, another where the engine read members in an execution of its own.
   * Null outside a query, and when no query records are wanted (engine .143).
   */
  public String getQueryExecutionId() {
    return queryExecutionId;
  }

  /** The client's request ({@link QueryRecord#getRequestId}), or null (engine .143). */
  public String getRequestId() {
    return requestId;
  }

  /** Unique per start of the server: ids start again with it (engine .143). */
  public String getServerRun() {
    return serverRun;
  }

  /** The MDX statement the execution belongs to, or null. */
  public String getStatementId() {
    return statementId;
  }

  /** The OpenTelemetry trace id, or null when tracing is off. */
  public String getTraceId() {
    return traceId;
  }

  public String getCatalog() {
    return catalog;
  }

  public String getSchema() {
    return schema;
  }

  /** The schema's checksum: which version of the schema the names belong to. */
  public String getSchemaChecksum() {
    return schemaChecksum;
  }

  /** The cube a segment's measures belong to; null for member reads. */
  public String getCube() {
    return cube;
  }

  /** The dialect, lower case (clickhouse, postgresql, hsqldb, databricks, ...), or null. */
  public String getDialect() {
    return dialect;
  }

  /** The star's fact table alias; null for member reads. */
  public String getFactTable() {
    return factTable;
  }

  /** The fact table's physical name, or null for a view. */
  public String getFactTableName() {
    return factTableName;
  }

  /** The Mondrian aggregate table the statement read instead of the fact table, or null. */
  public String getAggregateTable() {
    return aggregateTable;
  }

  /** The grouped (and possibly filtered) columns of a segment statement. */
  public List<Column> getColumns() {
    return columns;
  }

  public List<Measure> getMeasures() {
    return measures;
  }

  /** The levels a member read is for (unique names). */
  public List<String> getLevels() {
    return levels;
  }

  /** Number of grouping sets in one statement (1 without GROUPING SETS). */
  public int getGroupingSets() {
    return groupingSets;
  }

  /** Number of compound (multi-column) predicates. */
  public int getCompoundPredicates() {
    return compoundPredicates;
  }

  /** Number of cell requests the statement answers. */
  public int getCellRequests() {
    return cellRequests;
  }

  public int getRows() {
    return rows;
  }

  /** Execute time (until the first row), milliseconds; -1 when it never executed. */
  public long getExecuteMillis() {
    return executeMillis;
  }

  /** Execute and fetch, milliseconds. */
  public long getTotalMillis() {
    return totalMillis;
  }

  /** The exception class and message when the statement failed or was cancelled, or null. */
  public String getFailure() {
    return failure;
  }

  /**
   * The SQLState of the first {@link java.sql.SQLException} in the failure's cause chain, or null
   * (engine .126). A standard code, never the message: messages can quote values.
   */
  public String getFailureSqlState() {
    return failureSqlState;
  }

  /**
   * The vendor error code of that SQLException (ClickHouse: 241 memory limit, 62 syntax...), 0
   * when there is none (engine .126).
   */
  public int getFailureErrorCode() {
    return failureErrorCode;
  }

  /** The class of the innermost cause of the failure, or null (engine .126). */
  public String getFailureCause() {
    return failureCause;
  }

  /** The XML/A session id from the connection, or null. */
  public String getSessionId() {
    return sessionId;
  }

  /** The role the connection runs as (as in its connect string), or null. */
  public String getRole() {
    return role;
  }

  /** The SQL text. */
  public String getSql() {
    return sql;
  }

  /** Builds a record; used by the engine. */
  public static final class Builder {
    private Kind kind = Kind.OTHER;
    private long startMillis;
    private long sqlId;
    private String component;
    private String executionId;
    private String queryExecutionId;
    private String requestId;
    private String serverRun;
    private String statementId;
    private String traceId;
    private String catalog;
    private String schema;
    private String schemaChecksum;
    private String cube;
    private String dialect;
    private String factTable;
    private String factTableName;
    private String aggregateTable;
    private final List<Column> columns = new ArrayList<>();
    private final List<Measure> measures = new ArrayList<>();
    private final List<String> levels = new ArrayList<>();
    private int groupingSets = 1;
    private int compoundPredicates;
    private int cellRequests;
    private int rows;
    private long executeMillis = -1;
    private long totalMillis;
    private String failure;
    private String failureSqlState;
    private int failureErrorCode;
    private String failureCause;
    private String sessionId;
    private String role;
    private String sql;

    public Builder kind( Kind v ) {
      kind = v;
      return this;
    }

    public Kind kind() {
      return kind;
    }

    public Builder startMillis( long v ) {
      startMillis = v;
      return this;
    }

    public Builder sqlId( long v ) {
      sqlId = v;
      return this;
    }

    public Builder component( String v ) {
      component = v;
      return this;
    }

    public Builder executionId( String v ) {
      executionId = v;
      return this;
    }

    /** The query, the request and the server's run the statement belongs to. */
    public Builder query( String queryExecutionId, String requestId, String serverRun ) {
      this.queryExecutionId = queryExecutionId;
      this.requestId = requestId;
      this.serverRun = serverRun;
      return this;
    }

    public Builder statementId( String v ) {
      statementId = v;
      return this;
    }

    public Builder traceId( String v ) {
      traceId = v;
      return this;
    }

    public Builder catalog( String v ) {
      catalog = v;
      return this;
    }

    public Builder schema( String v ) {
      schema = v;
      return this;
    }

    public Builder schemaChecksum( String v ) {
      schemaChecksum = v;
      return this;
    }

    public Builder cube( String v ) {
      cube = v;
      return this;
    }

    public Builder dialect( String v ) {
      dialect = v;
      return this;
    }

    public Builder factTable( String alias, String name ) {
      factTable = alias;
      factTableName = name;
      return this;
    }

    public Builder aggregateTable( String v ) {
      aggregateTable = v;
      return this;
    }

    public Builder column( Column c ) {
      columns.add( c );
      return this;
    }

    public Builder measure( Measure m ) {
      measures.add( m );
      return this;
    }

    public Builder level( String uniqueName ) {
      levels.add( uniqueName );
      return this;
    }

    public Builder groupingSets( int v ) {
      groupingSets = v;
      return this;
    }

    public Builder compoundPredicates( int v ) {
      compoundPredicates = v;
      return this;
    }

    public Builder cellRequests( int v ) {
      cellRequests = v;
      return this;
    }

    public Builder rows( int v ) {
      rows = v;
      return this;
    }

    public Builder executeMillis( long v ) {
      executeMillis = v;
      return this;
    }

    public Builder totalMillis( long v ) {
      totalMillis = v;
      return this;
    }

    public Builder failure( String v ) {
      failure = v;
      return this;
    }

    public Builder failureSqlState( String v ) {
      failureSqlState = v;
      return this;
    }

    public Builder failureErrorCode( int v ) {
      failureErrorCode = v;
      return this;
    }

    public Builder failureCause( String v ) {
      failureCause = v;
      return this;
    }

    public Builder sessionId( String v ) {
      sessionId = v;
      return this;
    }

    public Builder role( String v ) {
      role = v;
      return this;
    }

    public Builder sql( String v ) {
      sql = v;
      return this;
    }

    public WorkloadRecord build() {
      return new WorkloadRecord( this );
    }
  }
}

// End WorkloadRecord.java
