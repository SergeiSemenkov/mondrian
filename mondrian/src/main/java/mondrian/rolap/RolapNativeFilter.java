/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2004-2005 TONBELLER AG
// Copyright (C) 2005-2005 Julian Hyde
// Copyright (C) 2005-2017 Hitachi Vantara
// All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.mdx.MdxVisitorImpl;
import mondrian.mdx.MemberExpr;
import mondrian.olap.*;
import mondrian.rolap.TupleReader.MemberBuilder;
import mondrian.rolap.aggmatcher.AggStar;
import mondrian.rolap.sql.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

/**
 * Computes a Filter(set, condition) in SQL.
 *
 * @author av
 * @since Nov 21, 2005
 */
public class RolapNativeFilter extends RolapNativeSet {

  public RolapNativeFilter() {
    super.setEnabled( MondrianProperties.instance().EnableNativeFilter.get() );
  }

  static class FilterConstraint extends SetConstraint {
    Exp filterExpr;

    public FilterConstraint( CrossJoinArg[] args, RolapEvaluator evaluator, Exp filterExpr ) {
      super( args, evaluator, true );
      this.filterExpr = filterExpr;
    }

    /**
     * {@inheritDoc}
     *
     * <p>
     * Overriding isJoinRequired() for native filters because we have to force a join to the fact table if the filter
     * expression references a measure.
     */
    protected boolean isJoinRequired() {
      // Use a visitor and check all member expressions.
      // If any of them is a measure, we will have to
      // force the join to the fact table. If it is something
      // else then we don't really care. It will show up in
      // the evaluator as a non-all member and trigger the
      // join when we call RolapNativeSet.isJoinRequired().
      final AtomicBoolean mustJoin = new AtomicBoolean( false );
      filterExpr.accept( new MdxVisitorImpl() {
        public Object visit( MemberExpr memberExpr ) {
          if ( memberExpr.getMember().isMeasure() ) {
            mustJoin.set( true );
            return null;
          }
          return super.visit( memberExpr );
        }
      } );
      return mustJoin.get() || ( getEvaluator().isNonEmpty() && super.isJoinRequired() );
    }

    /**
     * An aggregate table only when the filter joins the fact table. A condition on no measure
     * (FILTER(VALUES(Year), TRUE()), 1 = 1, a key test) reads the level from its dimension table;
     * from an aggregate table it got only the members with facts, so on FoodMart a year without
     * sales was lost (Power BI Tests on .40, engine .109).
     */
    @Override
    public boolean supportsAggTables() {
      return isJoinRequired() && super.supportsAggTables();
    }

    public void addConstraint( SqlQuery sqlQuery, RolapCube baseCube, AggStar aggStar ) {
      // Use aggregate table to generate filter condition
      RolapNativeSql sql = new RolapNativeSql( sqlQuery, aggStar, getEvaluator(), levels( args ) );
      String filterSql = sql.generateFilterCondition( filterExpr );
      if ( filterSql != null ) {
        // A condition on no measure aggregates nothing, so it belongs in WHERE. HSQLDB (the
        // bundled FoodMart) ignores a HAVING without an aggregate: Filter(<level>.Members, 1 = 0),
        // or a condition on another hierarchy's current member that came out false, returned
        // every member. Dialects that need aliases in HAVING keep it there.
        if ( sql.getStoredMeasure() == null && !sqlQuery.getDialect().requiresHavingAlias() ) {
          sqlQuery.addWhere( filterSql );
        } else {
          sqlQuery.addHaving( filterSql );
        }
      }

      if ( getEvaluator().isNonEmpty() || isJoinRequired() ) {
        // only apply context constraint if non empty, or
        // if a join is required to fulfill the filter condition
        super.addConstraint( sqlQuery, baseCube, aggStar );
      }
    }

    public boolean isSuported( DataSource ds ) {
      Evaluator evaluator = this.getEvaluator();
      SqlQuery testQuery = SqlQuery.newQuery( ds, "testQuery" );
      SqlTupleReader sqlTupleReader = new SqlTupleReader( this );

      Role role = evaluator.getSchemaReader().getRole();
      RolapSchemaReader reader = new RolapSchemaReader( role, evaluator.getSchemaReader().getSchema() );

      for ( CrossJoinArg arg : args ) {
        addLevel( sqlTupleReader, reader, arg );
      }

      RolapCube cube = (RolapCube) evaluator.getCube();
      this.addConstraint( testQuery, cube, sqlTupleReader.chooseAggStar( this, evaluator, cube ) );
      return testQuery.isSupported();
    }

    private void addLevel( TupleReader tr, RolapSchemaReader schemaReader, CrossJoinArg arg ) {
      RolapLevel level = arg.getLevel();
      if ( level == null ) {
        // Level can be null if the CrossJoinArg represent
        // an empty set.
        // This is used to push down the "1 = 0" predicate
        // into the emerging CJ so that the entire CJ can
        // be natively evaluated.
        tr.incrementEmptySets();
        return;
      }

      RolapHierarchy hierarchy = level.getHierarchy();
      MemberReader mr = schemaReader.getMemberReader( hierarchy );
      MemberBuilder mb = mr.getMemberBuilder();
      Util.assertTrue( mb != null, "MemberBuilder not found" );

      tr.addLevelMembers( level, mb, null );
    }

    public Object getCacheKey() {
      List<Object> key = new ArrayList<Object>();
      key.add( super.getCacheKey() );
      // Note required to use string in order for caching to work
      if ( filterExpr != null ) {
        key.add( filterExpr.toString() );
      }
      key.add( getEvaluator().isNonEmpty() );

      if ( this.getEvaluator() instanceof RolapEvaluator ) {
        key.add( ( (RolapEvaluator) this.getEvaluator() ).getSlicerMembers() );
      }

      return key;
    }
  }

  protected boolean restrictMemberTypes() {
    return true;
  }

  /** Whether a set is some members of its level: a list, or those beneath a member. */
  private static boolean isPartOfLevel( CrossJoinArg arg ) {
    if ( arg instanceof mondrian.rolap.sql.MemberListCrossJoinArg ) {
      return true;
    }
    final java.util.List<RolapMember> members = arg.getMembers();
    return members != null && !members.isEmpty() && !( members.size() == 1 && members.get( 0 ).isAll() );
  }

  NativeEvaluator createEvaluator( RolapEvaluator evaluator, FunDef fun, Exp[] args ) {
    if ( !isEnabled() ) {
      return null;
    }
    if ( !FilterConstraint.isValidContext( evaluator, restrictMemberTypes() ) ) {
      return null;
    }
    // is this "Filter(<set>, <numeric expr>)"
    String funName = fun.getName();
    if ( !"Filter".equalsIgnoreCase( funName ) ) {
      return null;
    }

    if ( args.length != 2 ) {
      return null;
    }

    // extract the set expression
    List<CrossJoinArg[]> allArgs = crossJoinArgFactory().checkCrossJoinArg( evaluator, args[0] );

    // checkCrossJoinArg returns a list of CrossJoinArg arrays. The first
    // array is the CrossJoin dimensions. The second array, if any,
    // contains additional constraints on the dimensions. If either the
    // list or the first array is null, then native cross join is not
    // feasible.
    if ( allArgs == null || allArgs.isEmpty() || allArgs.get( 0 ) == null ) {
      return null;
    }

    CrossJoinArg[] cjArgs = allArgs.get( 0 );
    if ( isPreferInterpreter( cjArgs, false ) ) {
      return null;
    }

    // extract "order by" expression
    SchemaReader schemaReader = evaluator.getSchemaReader();
    DataSource ds = schemaReader.getDataSource();

    // generate the WHERE condition
    // Need to generate where condition here to determine whether
    // or not the filter condition can be created. The filter
    // condition could change to use an aggregate table later in evaluation
    SqlQuery sqlQuery = SqlQuery.newQuery( ds, "NativeFilter" );
    RolapNativeSql sql = new RolapNativeSql( sqlQuery, null, evaluator, levels( cjArgs ) );
    final Exp filterExpr = args[1];
    String filterExprStr = sql.generateFilterCondition( filterExpr );
    if ( filterExprStr == null ) {
      return null;
    }
    // The SQL joins the fact table, so it returns only members with fact rows. A condition on a
    // measure that is true for an empty cell (IsEmpty(m), NOT (m > 100)) would lose every member
    // without facts: Filter(<years>.AllMembers, IsEmpty([Unit Sales])) returned no year where
    // MDX returns the years without sales (eMondrian .108, 2026-12-12). Such a condition stays in
    // MDX unless the axis is NON EMPTY, which drops those members anyway.
    if ( sql.getStoredMeasure() != null && !evaluator.isNonEmpty() && !falseWhenEmpty( filterExpr ) ) {
      return null;
    }

    // Check to see if evaluator contains a calculated member that can't be
    // expanded. This is necessary due to the SqlConstraintsUtils.
    // addContextConstraint()
    // method which gets called when generating the native SQL.
    if ( SqlConstraintUtils.containsCalculatedMember( Arrays.asList( evaluator.getNonAllMembers() ), true ) ) {
      return null;
    }

    // Without a measure the SQL reads the level's table alone, with the condition but not with what the set itself is:
    // Filter([Drink].Children, Name = "Dairy") gave the Dairy of Food as well (N77).
    if ( sql.getStoredMeasure() == null && !evaluator.isNonEmpty() && cjArgs.length == 1 && isPartOfLevel( cjArgs[0] ) ) {
      return null;
    }

    if ( sql.getStoredMeasure() == null && !evaluator.isNonEmpty() && isCheaperInMemory( schemaReader, cjArgs ) ) {
      return null;
    }

    final int savepoint = evaluator.savepoint();
    try {
      overrideContext( evaluator, cjArgs, sql.getStoredMeasure() );

      // no need to have any context if there is no measure, we are doing
      // a filter only on the current dimension. This prevents
      // SqlContextConstraint from expanding unnecessary calculated
      // members on the
      // slicer calling expandSupportedCalculatedMembers
      if ( !evaluator.isNonEmpty() && sql.getStoredMeasure() == null ) {
        // No need to have anything on the context
        for ( Member m : evaluator.getMembers() ) {
          evaluator.setContext( m.getLevel().getHierarchy().getDefaultMember() );
        }
      }
      // Now construct the TupleConstraint that contains both the CJ
      // dimensions and the additional filter on them.
      CrossJoinArg[] combinedArgs = cjArgs;
      if ( allArgs.size() == 2 ) {
        CrossJoinArg[] predicateArgs = allArgs.get( 1 );
        if ( predicateArgs != null ) {
          // Combined the CJ and the additional predicate args.
          combinedArgs = Util.appendArrays( cjArgs, predicateArgs );
        }
      }

      FilterConstraint constraint = new FilterConstraint( combinedArgs, evaluator, filterExpr );

      if ( !constraint.isSuported( ds ) ) {
        return null;
      }

      LOGGER.debug( "using native filter" );
      return new SetEvaluator( cjArgs, schemaReader, constraint );
    } finally {
      evaluator.restore( savepoint );
    }
  }

  /** So many combinations at most are tested in memory rather than in a join of unrelated tables. */
  private static final long MAX_COMBINATIONS_IN_MEMORY = 1000000;

  /**
   * Whether the filter is over columns of several dimensions, few enough to combine in memory. Without a measure
   * there is no fact table between the dimension tables, and the SQL joined them on nothing but the condition: (gender F
   * and one education, or gender M and another) was every customer with every customer, 105 million rows of FoodMart. In
   * the bundled HSQLDB that held up every other query for minutes (N49, 2026-12-27). There are never more members than
   * rows, so the members' combinations are no more than those of the rows.
   */
  private static boolean isCheaperInMemory( SchemaReader schemaReader, CrossJoinArg[] args ) {
    final Set<Dimension> dimensions = new HashSet<Dimension>();
    for ( CrossJoinArg arg : args ) {
      if ( arg.getLevel() == null ) {
        return false;
      }
      dimensions.add( arg.getLevel().getDimension() );
    }
    if ( dimensions.size() < 2 ) {
      return false;
    }
    long combinations = 1;
    for ( CrossJoinArg arg : args ) {
      final List<RolapMember> members = arg.getMembers();
      final long count = members != null ? members.size()
          : schemaReader.getLevelCardinality( arg.getLevel(), true, true );
      combinations *= Math.max( 1, count );
      if ( count < 0 || combinations > MAX_COMBINATIONS_IN_MEMORY ) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether {@code exp} is false for a cell whose measures are all empty, as MDX evaluates it: then
   * the members without fact rows, which the native SQL cannot return, are not in the result
   * anyway. A comparison of a measure is false on an empty cell (MDX and SQL agree on that),
   * {@code NOT IsEmpty(m)} is, an AND is when either side is, an OR when both are. Anything else
   * (IsEmpty, NOT over a comparison, arithmetic, functions) may be true there.
   */
  static boolean falseWhenEmpty( Exp exp ) {
    if ( !( exp instanceof FunCall ) ) {
      return false;
    }
    final FunCall call = (FunCall) exp;
    final String name = call.getFunName();
    final Exp[] args = call.getArgs();
    if ( "AND".equalsIgnoreCase( name ) && args.length == 2 ) {
      return falseWhenEmpty( args[0] ) || falseWhenEmpty( args[1] );
    }
    if ( "OR".equalsIgnoreCase( name ) && args.length == 2 ) {
      return falseWhenEmpty( args[0] ) && falseWhenEmpty( args[1] );
    }
    if ( "()".equals( name ) && args.length == 1 ) {
      return falseWhenEmpty( args[0] );
    }
    if ( "NOT".equalsIgnoreCase( name ) && args.length == 1 ) {
      Exp arg = args[0];
      while ( arg instanceof FunCall && "()".equals( ( (FunCall) arg ).getFunName() )
          && ( (FunCall) arg ).getArgs().length == 1 ) {
        arg = ( (FunCall) arg ).getArgs()[0];
      }
      return arg instanceof FunCall && "IsEmpty".equalsIgnoreCase( ( (FunCall) arg ).getFunName() )
          && isMeasure( ( (FunCall) arg ).getArgs()[0] );
    }
    if ( args.length == 2 && Arrays.asList( "=", "<>", "<", "<=", ">", ">=" ).contains( name ) ) {
      return ( isMeasure( args[0] ) && isConstantOrMeasure( args[1] ) )
          || ( isMeasure( args[1] ) && isConstantOrMeasure( args[0] ) );
    }
    return false;
  }

  private static boolean isMeasure( Exp exp ) {
    return exp instanceof MemberExpr && ( (MemberExpr) exp ).getMember().isMeasure()
        && !( (MemberExpr) exp ).getMember().isCalculated();
  }

  private static boolean isConstantOrMeasure( Exp exp ) {
    return exp instanceof Literal || isMeasure( exp );
  }

  private static RolapLevel[] levels( CrossJoinArg[] args ) {
    RolapLevel[] levels = new RolapLevel[args.length];
    for ( int i = 0; i < args.length; i++ ) {
      levels[i] = args[i].getLevel();
    }
    return levels;
  }
}
// End RolapNativeFilter.java
