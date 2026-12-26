/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.rolap;

import mondrian.olap.Cube;
import mondrian.olap.Hierarchy;
import mondrian.olap.MondrianDef;
import mondrian.olap.Util;
import mondrian.rolap.agg.ListColumnPredicate;
import mondrian.rolap.agg.LiteralStarPredicate;
import mondrian.rolap.agg.Segment;
import mondrian.rolap.agg.ValueColumnPredicate;
import mondrian.rolap.sql.SqlQuery;
import mondrian.server.Execution;
import mondrian.server.Locus;
import mondrian.server.Workload;
import mondrian.spi.Dialect;
import mondrian.spi.QueryRecord;
import mondrian.spi.WorkloadRecord;
import mondrian.trace.Tracing;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the {@link WorkloadRecord} of a SQL statement (engine .125): its shape where the
 * statement is created ({@link #segment}, {@link #tuples}, {@link #drillThrough}), attached to the
 * statement's {@link SqlStatement.StatementLocus}, and its cost and context when
 * {@link SqlStatement#close()} runs ({@link #finish}). Every method returns at once when no
 * workload listener is active, and none of them throws: a record that cannot be built is not
 * sent, the statement is never affected.
 */
public final class RolapWorkload {
  /** {@link WorkloadRecord.Column#getValueCount()} for a range or other condition (not a list). */
  public static final int CONDITION = -2;

  private RolapWorkload() {
  }

  /** Whether records are wanted: a listener exists and is enabled. */
  public static boolean wanted() {
    return Workload.active() != null;
  }

  /**
   * The shape of a segment statement: the star's fact table, the default grouping set's columns
   * with their restrictions, the measures. Null when no record is wanted or it cannot be built.
   */
  public static WorkloadRecord.Builder segment(
    RolapStar star, RolapStar.Column[] columns, StarColumnPredicate[] predicates, List<Segment> segments,
    int groupingSets, int compoundPredicates, int cellRequestCount, String aggregateTable ) {
    if ( !wanted() ) {
      return null;
    }
    try {
      SqlQuery sqlQuery = star.getSqlQuery();
      WorkloadRecord.Builder b = new WorkloadRecord.Builder()
        .kind( WorkloadRecord.Kind.SEGMENT )
        .factTable( star.getFactTable().getAlias(), physicalName( star.getFactTable() ) )
        .aggregateTable( aggregateTable )
        .dialect( dialectName( star.getSqlQueryDialect() ) )
        .groupingSets( groupingSets )
        .compoundPredicates( compoundPredicates )
        .cellRequests( cellRequestCount );

      String cubeName = segments.isEmpty() ? null : segments.get( 0 ).measure.getCubeName();
      b.cube( cubeName );
      Map<RolapStar.Column, String> levels = levelsOf( star, cubeName );

      for ( int i = 0; i < columns.length; i++ ) {
        RolapStar.Column c = columns[ i ];
        RolapStar.Table table = c.getTable();
        b.column( new WorkloadRecord.Column(
          levels.get( c ),
          table.getAlias(),
          physicalName( table ),
          c.generateExprString( sqlQuery ),
          joinToFact( table, sqlQuery ),
          valueCount( i < predicates.length ? predicates[ i ] : null ) ) );
      }
      Set<RolapStar.Measure> seen = new LinkedHashSet<>();
      for ( Segment s : segments ) {
        if ( seen.add( s.measure ) ) {
          RolapStar.Measure m = s.measure;
          b.measure( new WorkloadRecord.Measure(
            m.getName(),
            m.getAggregator() == null ? null : m.getAggregator().getName(),
            m.getAggregatorImplementation(),
            m.getExpression() == null ? null : m.generateExprString( sqlQuery ) ) );
        }
      }
      return b;
    } catch ( Throwable t ) {
      return null;
    }
  }

  /** The shape of a member read: the levels it reads. */
  public static WorkloadRecord.Builder tuples( List<? extends RolapLevel> levels ) {
    if ( !wanted() ) {
      return null;
    }
    WorkloadRecord.Builder b = new WorkloadRecord.Builder().kind( WorkloadRecord.Kind.TUPLES );
    if ( levels != null ) {
      for ( RolapLevel level : levels ) {
        if ( level != null ) {
          b.level( level.getUniqueName() );
        }
      }
    }
    return b;
  }

  /** The shape of a drill-through: its cube. */
  public static WorkloadRecord.Builder drillThrough( String cube ) {
    if ( !wanted() ) {
      return null;
    }
    return new WorkloadRecord.Builder().kind( WorkloadRecord.Kind.DRILL_THROUGH ).cube( cube );
  }

  /**
   * Completes the record of a closed statement and sends it. {@code shape} is what the statement's
   * creator attached, or null (then the record says only what kind of statement it was and what it
   * cost).
   */
  static void finish(
    WorkloadRecord.Builder shape, Locus locus, String purpose, long sqlId, String sql, long startMillis,
    long executeMillis, long totalMillis, int rows, Throwable failure ) {
    mondrian.spi.WorkloadListener listener = Workload.active();
    if ( listener == null ) {
      return;
    }
    try {
      WorkloadRecord.Builder b = shape != null ? shape : new WorkloadRecord.Builder().kind( kindOf( purpose ) );
      b.sqlId( sqlId )
        .sql( sql )
        .startMillis( startMillis )
        .executeMillis( executeMillis )
        .totalMillis( totalMillis )
        .rows( rows )
        .traceId( Tracing.currentTraceId() );
      if ( failure != null ) {
        String message = failure.getMessage();
        b.failure( failure.getClass().getName()
          + ( message == null ? "" : ": " + ( message.length() > 300 ? message.substring( 0, 300 ) : message ) ) );
        // The codes and the innermost cause's class (engine .126): what a reader needs to tell
        // failures apart without the messages, which can quote values.
        Throwable innermost = failure;
        java.sql.SQLException sqlFailure = null;
        for ( int i = 0; innermost != null && i < 20; i++ ) {
          if ( sqlFailure == null && innermost instanceof java.sql.SQLException ) {
            sqlFailure = (java.sql.SQLException) innermost;
          }
          if ( innermost.getCause() == null || innermost.getCause() == innermost ) {
            break;
          }
          innermost = innermost.getCause();
        }
        int code = 0;
        if ( sqlFailure != null ) {
          b.failureSqlState( sqlFailure.getSQLState() );
          code = sqlFailure.getErrorCode();
        }
        if ( code == 0 ) {
          // Some drivers keep the database's code on their own exception, not on the
          // SQLException (ClickHouse JDBC v2: ServerException.getCode(), getErrorCode() is 0).
          code = vendorCode( failure );
        }
        b.failureErrorCode( code );
        if ( innermost != null && innermost != failure ) {
          b.failureCause( innermost.getClass().getName() );
        }
      }
      if ( locus != null ) {
        b.component( locus.component );
        context( b, locus.execution );
      }
      Workload.emit( listener, b.build() );
    } catch ( Throwable t ) {
      // A record that cannot be built is not sent.
    }
  }

  /** The first non-zero getCode()/getErrorCode() in the cause chain, 0 when there is none. */
  static int vendorCode( Throwable failure ) {
    Throwable t = failure;
    for ( int i = 0; t != null && i < 20; i++ ) {
      for ( String name : new String[] { "getErrorCode", "getCode" } ) {
        try {
          java.lang.reflect.Method m = t.getClass().getMethod( name );
          if ( m.getParameterCount() == 0
            && ( m.getReturnType() == int.class || m.getReturnType() == Integer.class ) ) {
            Object v = m.invoke( t );
            if ( v instanceof Integer && (Integer) v != 0 ) {
              return (Integer) v;
            }
          }
        } catch ( Throwable ignored ) {
          // no such method, or not readable: try the next
        }
      }
      if ( t.getCause() == t ) {
        break;
      }
      t = t.getCause();
    }
    return 0;
  }

  private static void context( WorkloadRecord.Builder b, Execution execution ) {
    if ( execution == null || execution == Execution.NONE ) {
      return;
    }
    b.executionId( String.valueOf( execution.getId() ) );
    final mondrian.server.ClientRequest request = execution.getClientRequest();
    final long query = request == null ? -1 : execution.getClientQueryId();
    b.query( query < 0 ? null : String.valueOf( query ), request == null ? null : request.getId(),
      mondrian.server.ClientRequest.SERVER_RUN );
    mondrian.server.Statement statement = execution.getMondrianStatement();
    if ( statement == null ) {
      return;
    }
    b.statementId( String.valueOf( statement.getId() ) );
    RolapConnection connection = statement.getMondrianConnection();
    if ( connection == null ) {
      return;
    }
    Util.PropertyList info = connection.getConnectInfo();
    if ( info != null ) {
      b.sessionId( info.get( "sessionId" ) );
      b.role( info.get( RolapConnectionProperties.Role.name() ) );
    }
    b.catalog( connection.getCatalogName() );
    RolapSchema schema = connection.getSchema();
    if ( schema != null ) {
      b.schema( schema.getName() );
      if ( schema.getChecksum() != null ) {
        b.schemaChecksum( schema.getChecksum().toString() );
      }
      if ( b.kind() != WorkloadRecord.Kind.SEGMENT && schema.getDialect() != null ) {
        b.dialect( dialectName( schema.getDialect() ) );
      }
    }
  }

  /** Shapes kept in a query's record, and segments looked at for them. */
  private static final int MAX_SHAPES = 20;
  private static final int MAX_SEGMENTS = 5000;

  /** Builds the record of a client's query and leaves it with its request. Never throws. */
  static void finishQuery(
    mondrian.server.ClientRequest request, Execution execution, long startMillis, long executeMillis,
    mondrian.olap.Result result, Throwable failure ) {
    try {
      final mondrian.server.Statement statement = execution.getMondrianStatement();
      final RolapConnection connection = statement.getMondrianConnection();
      final RolapSchema schema = connection.getSchema();
      final Util.PropertyList info = connection.getConnectInfo();
      final Cube cube = statement.getQuery() == null ? null : statement.getQuery().getCube();
      final QueryRecord.Builder b = new QueryRecord.Builder()
        .start( startMillis )
        .ids( mondrian.server.ClientRequest.SERVER_RUN, request.getId(), String.valueOf( execution.getId() ),
          String.valueOf( statement.getId() ), Tracing.currentTraceId() )
        .model( connection.getCatalogName(), schema == null ? null : schema.getName(),
          schema == null || schema.getChecksum() == null ? null : schema.getChecksum().toString(),
          cube == null ? null : cube.getName() )
        .caller( info.get( "sessionId" ), info.get( RolapConnectionProperties.Role.name() ) )
        .executeMillis( executeMillis )
        .cells( result == null ? -1 : result.getCellsCount(), execution.getCellCacheMissCount() )
        .failure( failure == null ? null : failure.getClass().getName() );
      shapes( b, execution.getUsedSegments() );
      request.queryFinished( execution.getId(), b );
    } catch ( Throwable t ) {
      // A record that cannot be built is not sent.
    } finally {
      execution.setUsedSegments( null );
    }
  }

  /** What the query's cells were, from the segments they were read from, whoever loaded those. */
  private static void shapes( QueryRecord.Builder b, java.util.Collection<Segment> segments ) {
    if ( segments == null || segments.isEmpty() ) {
      return;
    }
    final Map<java.util.List<Object>, Segment> first = new java.util.LinkedHashMap<>();
    final Map<java.util.List<Object>, Set<String>> measures = new HashMap<>();
    int n = 0;
    for ( Segment s : segments ) {
      if ( ++n > MAX_SEGMENTS ) {
        break;
      }
      final int[] values = new int[ s.predicates.length ];
      for ( int i = 0; i < values.length; i++ ) {
        values[ i ] = valueCount( s.predicates[ i ] );
      }
      final java.util.List<Object> key = java.util.Arrays.asList(
        System.identityHashCode( s.getStar() ), s.measure.getCubeName(), s.getConstrainedColumnsBitKey(),
        java.util.Arrays.hashCode( values ), compoundCount( s ), s.subcubePredicate != null );
      first.putIfAbsent( key, s );
      measures.computeIfAbsent( key, k -> new java.util.TreeSet<>() ).add( s.measure.getName() );
    }
    final java.util.List<QueryRecord.Shape> shapes = new java.util.ArrayList<>();
    final Map<java.util.List<Object>, Map<RolapStar.Column, String>> levels = new HashMap<>();
    for ( Map.Entry<java.util.List<Object>, Segment> e : first.entrySet() ) {
      if ( shapes.size() == MAX_SHAPES ) {
        break;
      }
      final Segment s = e.getValue();
      final RolapStar star = s.getStar();
      final Map<RolapStar.Column, String> names = levels.computeIfAbsent(
        e.getKey().subList( 0, 2 ), k -> levelsOf( star, s.measure.getCubeName() ) );
      final java.util.List<QueryRecord.Level> ls = new java.util.ArrayList<>();
      final RolapStar.Column[] columns = s.getColumns();
      for ( int i = 0; i < columns.length; i++ ) {
        final String name = names.get( columns[ i ] );
        ls.add( new QueryRecord.Level(
          name != null ? name : columns[ i ].generateExprString( star.getSqlQuery() ),
          valueCount( i < s.predicates.length ? s.predicates[ i ] : null ) ) );
      }
      shapes.add( new QueryRecord.Shape(
        s.measure.getCubeName(), star.getFactTable().getAlias(), ls,
        new java.util.ArrayList<>( measures.get( e.getKey() ) ), compoundCount( s ), s.subcubePredicate != null ) );
    }
    b.shapes( shapes, first.size() - shapes.size() );
  }

  private static int compoundCount( Segment s ) {
    return s.getCompoundPredicateList() == null ? 0 : s.getCompoundPredicateList().size();
  }

  private static WorkloadRecord.Kind kindOf( String purpose ) {
    if ( "CELL_SEGMENT".equals( purpose ) ) {
      return WorkloadRecord.Kind.SEGMENT;
    }
    if ( "TUPLES".equals( purpose ) ) {
      return WorkloadRecord.Kind.TUPLES;
    }
    if ( "DRILL_THROUGH".equals( purpose ) ) {
      return WorkloadRecord.Kind.DRILL_THROUGH;
    }
    return WorkloadRecord.Kind.OTHER;
  }

  /** The cube's level for each star column that is a level's key, for this star. */
  private static Map<RolapStar.Column, String> levelsOf( RolapStar star, String cubeName ) {
    Map<RolapStar.Column, String> map = new HashMap<>();
    if ( cubeName == null || star.getSchema() == null ) {
      return map;
    }
    Cube cube = star.getSchema().lookupCube( cubeName, false );
    if ( !( cube instanceof RolapCube ) ) {
      return map;
    }
    for ( Hierarchy h : ( (RolapCube) cube ).getHierarchies() ) {
      if ( !( h instanceof RolapCubeHierarchy ) ) {
        continue;
      }
      for ( RolapCubeLevel level : ( (RolapCubeHierarchy) h ).getLevels() ) {
        RolapStar.Column c = level.getStarKeyColumn();
        if ( c != null && c.getStar() == star ) {
          map.putIfAbsent( c, level.getUniqueName() );
        }
      }
    }
    return map;
  }

  /** The fact table's column the table's join path starts from; null for the fact table itself. */
  private static String joinToFact( RolapStar.Table table, SqlQuery sqlQuery ) {
    RolapStar.Table t = table;
    while ( t.getParentTable() != null && t.getParentTable().getParentTable() != null ) {
      t = t.getParentTable();
    }
    if ( t.getParentTable() == null || t.getJoinCondition() == null ) {
      return null;
    }
    return t.getJoinCondition().getLeft( sqlQuery );
  }

  private static int valueCount( StarColumnPredicate p ) {
    if ( p == null ) {
      return -1;
    }
    if ( p instanceof LiteralStarPredicate ) {
      return ( (LiteralStarPredicate) p ).getValue() ? -1 : 0;
    }
    if ( p instanceof ValueColumnPredicate ) {
      return 1;
    }
    if ( p instanceof ListColumnPredicate ) {
      return ( (ListColumnPredicate) p ).getPredicates().size();
    }
    return CONDITION;
  }

  private static String physicalName( RolapStar.Table table ) {
    MondrianDef.Relation r = table.getRelation();
    if ( r instanceof MondrianDef.Table ) {
      MondrianDef.Table t = (MondrianDef.Table) r;
      return t.schema == null ? t.name : t.schema + "." + t.name;
    }
    return null;
  }

  static String dialectName( Dialect dialect ) {
    if ( dialect == null ) {
      return null;
    }
    Dialect.DatabaseProduct p = dialect.getDatabaseProduct();
    return p == null || p == Dialect.DatabaseProduct.UNKNOWN
      ? dialect.getClass().getSimpleName().toLowerCase()
      : p.name().toLowerCase();
  }
}

// End RolapWorkload.java
