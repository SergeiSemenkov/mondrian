/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2004-2005 TONBELLER AG
// Copyright (C) 2005-2005 Julian Hyde
// Copyright (C) 2005-2020 Hitachi Vantara and others
// All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.calc.TupleCollections;
import mondrian.calc.ResultStyle;
import mondrian.calc.TupleList;
import mondrian.calc.impl.DelegatingTupleList;
import mondrian.olap.Access;
import mondrian.olap.DelegatingSchemaReader;
import mondrian.olap.Evaluator;
import mondrian.olap.Hierarchy;
import mondrian.olap.Level;
import mondrian.olap.Member;
import mondrian.olap.MondrianProperties;
import mondrian.olap.NativeEvaluator;
import mondrian.olap.ResultStyleException;
import mondrian.olap.Role;
import mondrian.olap.SchemaReader;
import mondrian.olap.Util;
import mondrian.rolap.TupleReader.MemberBuilder;
import mondrian.rolap.aggmatcher.AggStar;
import mondrian.rolap.cache.HardSmartCache;
import mondrian.rolap.cache.SmartCache;
import mondrian.rolap.cache.StrongSmartCache;

import mondrian.rolap.sql.CrossJoinArg;
import mondrian.rolap.sql.CrossJoinArgFactory;
import mondrian.rolap.sql.MemberChildrenConstraint;
import mondrian.rolap.sql.MemberListCrossJoinArg;
import mondrian.rolap.sql.SqlQuery;
import mondrian.rolap.sql.TupleConstraint;
import org.apache.commons.collections.Predicate;

import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import static org.apache.commons.collections.CollectionUtils.exists;
import static org.apache.commons.collections.CollectionUtils.filter;

/**
 * Analyses set expressions and executes them in SQL if possible. Supports crossjoin, member.children, level.members and
 * member.descendants - all in non empty mode, i.e. there is a join to the fact table.<p/>
 *
 * <p>TODO: the order of the result is different from the order of the
 * enumeration. Should sort.
 *
 * @author av
 * @since Nov 12, 2005
 */
public abstract class RolapNativeSet extends RolapNative {
  protected static final Logger LOGGER =
    LogManager.getLogger( RolapNativeSet.class );

  private SmartCache<Object, TupleList> cache =
    new StrongSmartCache<Object, TupleList>();

  /**
   * Returns whether certain member types (e.g. calculated members) should disable native SQL evaluation for
   * expressions
   * containing them.
   *
   * <p>If true, expressions containing calculated members will be evaluated
   * by the interpreter, instead of using SQL.
   *
   * <p>If false, calc members will be ignored and the computation will be
   * done in SQL, returning more members than requested.  This is ok, if the superflous members are filtered out in
   * java
   * code afterwards.
   *
   * @return whether certain member types should disable native SQL evaluation
   */
  protected abstract boolean restrictMemberTypes();

  protected CrossJoinArgFactory crossJoinArgFactory() {
    return new CrossJoinArgFactory( restrictMemberTypes() );
  }

  /**
   * Constraint for non empty {crossjoin, member.children, member.descendants, level.members}
   */
  protected abstract static class SetConstraint extends SqlContextConstraint {
    CrossJoinArg[] args;

    SetConstraint(
      CrossJoinArg[] args,
      RolapEvaluator evaluator,
      boolean strict ) {
      super( evaluator, strict );
      this.args = args;
    }

    /**
     * {@inheritDoc}
     *
     * <p>If there is a crossjoin, we need to join the fact table - even if
     * the evaluator context is empty.
     */
    protected boolean isJoinRequired() {
      return args.length > 1 || super.isJoinRequired();
    }

    public void addConstraint(
      SqlQuery sqlQuery,
      RolapCube baseCube,
      AggStar aggStar ) {
      super.addConstraint( sqlQuery, baseCube, aggStar );
      for ( CrossJoinArg arg : args ) {
        if ( canApplyCrossJoinArgConstraint( arg ) ) {
          RolapLevel level = arg.getLevel();
          if ( level == null || levelIsOnBaseCube( baseCube, level ) ) {
            arg.addConstraint( sqlQuery, baseCube, aggStar );
          }
        }
      }

      // Apply subcube predicate to native set SQL.
      final Evaluator evaluator = getEvaluator();
      if ( evaluator instanceof RolapEvaluator ) {
        final StarPredicate subcubePredicate =
          ( (RolapEvaluator) evaluator ).getSubcubePredicate();
        // A virtual cube has no star: it reaches here only for a read of a
        // level's members that joins no fact table (the context needs no join),
        // which a subselect cannot restrict without one. The members stay those
        // of the level, as the MDX asks; the caller tests them for data itself.
        // Rendering the predicate threw a NullPointerException
        // (NonEmptyCrossJoin falling back to <level>.AllMembers on a virtual
        // cube under a subselect, BI01 webportal total, 2026-12-11).
        if ( subcubePredicate != null && ( aggStar != null || baseCube.getStar() != null ) ) {
          final StarPredicate predicate;
          if ( aggStar != null ) {
            // On the aggregate's own columns, which join their tables as they render.
            // SqlTupleReader.chooseAggStar chose this aggregate only if they can be.
            final List<StarPredicate> onAggregate =
              mondrian.rolap.agg.AggregatePredicates.onAggregate(
                Collections.singletonList( subcubePredicate ), aggStar );
            if ( onAggregate == null ) {
              throw Util.newInternal(
                "subcube predicate not on aggregate " + aggStar.getFactTable().getName() );
            }
            predicate = onAggregate.get( 0 );
          } else {
            // Ensure the fact table and any constrained dimension tables are
            // present in FROM/JOIN before rendering predicate SQL.
            baseCube.getStar().getFactTable().addToFrom( sqlQuery, false, true );
            // Mapped columns on the fact itself (AttributeMapping): no join
            // to their dimension table only to test the subselect.
            predicate =
              mondrian.rolap.agg.FactColumnPredicates.onFact( subcubePredicate );
            for ( RolapStar.Column column
              : predicate.getConstrainedColumnList() ) {
              if ( column != null
                && !mondrian.rolap.agg.FactColumnPredicates.isOnFact( column ) ) {
                column.getTable().addToFrom( sqlQuery, false, true );
              }
            }
          }

          final StringBuilder buf = new StringBuilder();
          predicate.toSql( sqlQuery, buf );
          final String where = buf.toString();
          if ( where.length() > 0 && !"true".equals( where ) ) {
            sqlQuery.addWhere( where );
          }
        }
      }
    }

    /**
     * If the cross join argument has calculated members in its enumerated set, ignore the constraint since we won't
     * produce that set through the native sql and instead will simply enumerate through the members in the set
     */
    protected boolean canApplyCrossJoinArgConstraint( CrossJoinArg arg ) {
      return !( arg instanceof MemberListCrossJoinArg )
        || !( (MemberListCrossJoinArg) arg ).hasCalcMembers();
    }

    private boolean levelIsOnBaseCube(
      final RolapCube baseCube, final RolapLevel level ) {
      return baseCube.findBaseCubeHierarchy( level.getHierarchy() ) != null;
    }

    /**
     * Returns null to prevent the member/childern from being cached. There exists no valid MemberChildrenConstraint
     * that would fetch those children that were extracted as a side effect from evaluating a non empty crossjoin
     */
    public MemberChildrenConstraint getMemberChildrenConstraint(
      RolapMember parent ) {
      return null;
    }

    /**
     * returns a key to cache the result
     */
    public Object getCacheKey() {
      List<Object> key = new ArrayList<Object>();
      key.add( super.getCacheKey() );
      final Evaluator evaluator = getEvaluator();
      if ( evaluator instanceof RolapEvaluator ) {
        final StarPredicate subcubePredicate =
          ( (RolapEvaluator) evaluator ).getSubcubePredicate();
        if ( subcubePredicate != null ) {
          key.add( subcubePredicate.toString() );
        }
      }
      // only add args that will be retrieved through native sql;
      // args that are sets with calculated members aren't executed
      // natively
      for ( CrossJoinArg arg : args ) {
        if ( canApplyCrossJoinArgConstraint( arg ) ) {
          key.add( arg );
        }
      }
      return key;
    }
  }

  protected class SetEvaluator implements NativeEvaluator {
    private final CrossJoinArg[] args;
    private final SchemaReaderWithMemberReaderAvailable schemaReader;
    private final TupleConstraint constraint;
    private int maxRows = 0;
    private boolean completeWithNullValues;
    private boolean keepSetOrder = true;

    public SetEvaluator(
      CrossJoinArg[] args,
      SchemaReader schemaReader,
      TupleConstraint constraint ) {
      this.args = args;
      if ( schemaReader instanceof SchemaReaderWithMemberReaderAvailable ) {
        this.schemaReader =
          (SchemaReaderWithMemberReaderAvailable) schemaReader;
      } else {
        this.schemaReader =
          new SchemaReaderWithMemberReaderCache( schemaReader );
      }
      this.constraint = constraint;
    }

    /** False where the SQL's own order is the result (TopCount). */
    void setKeepSetOrder( boolean keepSetOrder ) {
      this.keepSetOrder = keepSetOrder;
    }

    public void setCompleteWithNullValues( boolean completeWithNullValues ) {
      this.completeWithNullValues = completeWithNullValues;
    }

    public Object execute( ResultStyle desiredResultStyle ) {
      switch ( desiredResultStyle ) {
        case ITERABLE:
          for ( CrossJoinArg arg : this.args ) {
            if ( arg.getLevel().getDimension().isHighCardinality() ) {
              // If any of the dimensions is a HCD,
              // use the proper tuple reader.
              return executeList(
                new HighCardSqlTupleReader( constraint ) );
            }
            // Use the regular tuple reader.
            return executeList(
              new SqlTupleReader( constraint ) );
          }
        case MUTABLE_LIST:
        case LIST:
          return executeList( new SqlTupleReader( constraint ) );
        default:
          throw ResultStyleException.generate(
            ResultStyle.ITERABLE_MUTABLELIST_LIST,
            Collections.singletonList( desiredResultStyle ) );
      }
    }

    protected TupleList executeList( final SqlTupleReader tr ) {
      tr.setMaxRows( maxRows );
      for ( CrossJoinArg arg : args ) {
        addLevel( tr, arg );
      }

      // Look up the result in cache; we can't return the cached
      // result if the tuple reader contains a target with calculated
      // members because the cached result does not include those
      // members; so we still need to cross join the cached result
      // with those enumerated members.
      //
      // The key needs to include the arguments (projection) as well as
      // the constraint, because it's possible (see bug MONDRIAN-902)
      // that independent axes have identical constraints but different
      // args (i.e. projections). REVIEW: In this case, should we use the
      // same cached result and project different columns?
      //
      // [MONDRIAN-2411] adds the roles to the key. Normally, the
      // schemaReader would apply the roles, but we cache the lists over
      // its head.
      List<Object> key = new ArrayList<Object>();
      key.add( tr.getCacheKey() );
      key.addAll( Arrays.asList( args ) );
      key.add( maxRows );
      key.add( schemaReader.getRole() );
      // a list read for a connection that shows a ragged hierarchy's hidden
      // members must not serve one that hides them, nor the other way round
      key.add( exposesPlaceholders() );

      TupleList result = cache.get( key );
      boolean hasEnumTargets = ( tr.getEnumTargetCount() > 0 );
      if ( result != null && !hasEnumTargets ) {
        if ( listener != null ) {
          TupleEvent e = new TupleEvent( this, tr );
          listener.foundInCache( e );
        }
        return new DelegatingTupleList(
          args.length, Util.<List<Member>>cast( result ) );
      }

      // execute sql and store the result
      if ( result == null && listener != null ) {
        TupleEvent e = new TupleEvent( this, tr );
        listener.executingSql( e );
      }

      // if we don't have a cached result in the case where we have
      // enumerated targets, then retrieve and cache that partial result
      TupleList partialResult = result;
      List<List<RolapMember>> newPartialResult = null;
      if ( hasEnumTargets && partialResult == null ) {
        newPartialResult = new ArrayList<List<RolapMember>>();
      }
      DataSource dataSource = schemaReader.getDataSource();
      if ( args.length == 1 ) {
        result =
          tr.readMembers(
            dataSource, partialResult, newPartialResult );
      } else {
        result =
          tr.readTuples(
            dataSource, partialResult, newPartialResult );
      }

      // Check limit of result size already is too large
      Util.checkCJResultLimit( result.size() );

      // Did not get as many members as expected - try to complete using
      // less constraints
      if ( completeWithNullValues && result.size() < maxRows ) {
        RolapLevel l = args[ 0 ].getLevel();
        List<RolapMember> list = new ArrayList<RolapMember>();
        for ( List<Member> lm : result ) {
          for ( Member m : lm ) {
            list.add( (RolapMember) m );
          }
        }
        SqlTupleReader str = new SqlTupleReader(
          new MemberExcludeConstraint(
            list, l,
            constraint instanceof SetConstraint
              ? (SetConstraint) constraint : null ) );
        str.setAllowHints( false );
        for ( CrossJoinArg arg : args ) {
          addLevel( str, arg );
        }

        str.setMaxRows( maxRows - result.size() );
        result.addAll(
          str.readMembers(
            dataSource, null, new ArrayList<List<RolapMember>>() ) );
      }

      if ( keepSetOrder ) {
        result = inSetOrder( result );
      }

      if ( !MondrianProperties.instance().DisableCaching.get() ) {
        if ( hasEnumTargets ) {
          if ( newPartialResult != null ) {
            cache.put(
              key,
              new DelegatingTupleList(
                args.length,
                Util.<List<Member>>cast( newPartialResult ) ) );
          }
        } else {
          cache.put( key, result );
        }
      }
      return filterInaccessibleTuples( result );
    }

    /**
     * The tuples in the order of the crossjoin, the first set slowest, each listed set in the order
     * it was written (engine .143). The SQL sorts by the levels' own order: {[S], [M]} came back
     * as M, S, and Head of it returned another member.
     */
    private TupleList inSetOrder( TupleList tuples ) {
      final List<Map<Member, Integer>> ranks = new ArrayList<>();
      int last = -1;
      for ( int i = 0; i < args.length; i++ ) {
        Map<Member, Integer> rank = null;
        if ( args[ i ] instanceof MemberListCrossJoinArg
          && !( (MemberListCrossJoinArg) args[ i ] ).isExclude()
          && args[ i ].getMembers() != null && args[ i ].getMembers().size() > 1 ) {
          rank = new HashMap<>();
          for ( RolapMember member : args[ i ].getMembers() ) {
            rank.putIfAbsent( member, rank.size() );
          }
          last = i;
        }
        ranks.add( rank );
      }
      if ( last < 0 || tuples.size() < 2 || isInSetOrder( tuples, ranks, last ) ) {
        return tuples;
      }
      final TupleList ordered = TupleCollections.createList( args.length, tuples.size() );
      addInSetOrder( new ArrayList<>( tuples ), ranks, 0, last, ordered );
      return ordered;
    }

    private boolean isInSetOrder( TupleList tuples, List<Map<Member, Integer>> ranks, int last ) {
      List<Member> before = null;
      for ( List<Member> tuple : tuples ) {
        for ( int i = 0; before != null && i <= last; i++ ) {
          if ( !before.get( i ).equals( tuple.get( i ) ) ) {
            if ( rank( ranks.get( i ), before.get( i ) ) > rank( ranks.get( i ), tuple.get( i ) ) ) {
              return false;
            }
            break;
          }
        }
        before = tuple;
      }
      return true;
    }

    /** One set after the other: a set that is not listed keeps the order its SQL gave it. */
    private void addInSetOrder(
      List<List<Member>> tuples, List<Map<Member, Integer>> ranks, int i, int last, TupleList ordered ) {
      if ( i > last || tuples.size() == 1 ) {
        ordered.addAll( tuples );
        return;
      }
      final Map<Member, List<List<Member>>> groups = new LinkedHashMap<>();
      for ( List<Member> tuple : tuples ) {
        groups.computeIfAbsent( tuple.get( i ), k -> new ArrayList<>() ).add( tuple );
      }
      final List<Member> members = new ArrayList<>( groups.keySet() );
      final Map<Member, Integer> rank = ranks.get( i );
      members.sort( ( a, b ) -> Integer.compare( rank( rank, a ), rank( rank, b ) ) );
      for ( Member member : members ) {
        addInSetOrder( groups.get( member ), ranks, i + 1, last, ordered );
      }
    }

    private int rank( Map<Member, Integer> rank, Member member ) {
      return rank == null ? 0 : rank.getOrDefault( member, Integer.MAX_VALUE );
    }

    /**
     * Checks access rights and hidden status on the members in each tuple in tupleList.
     */
    private TupleList filterInaccessibleTuples( TupleList tupleList ) {
      if ( needsFiltering( tupleList ) ) {
        final Predicate memberInaccessible =
          memberInaccessiblePredicate();
        filter(
          tupleList, tupleAccessiblePredicate( memberInaccessible ) );
      }
      return tupleList;
    }

    private boolean needsFiltering( TupleList tupleList ) {
      return tupleList.size() > 0
        && exists( tupleList.get( 0 ), needsFilterPredicate() );
    }

    private Predicate needsFilterPredicate() {
      return new Predicate() {
        public boolean evaluate( Object o ) {
          Member member = (Member) o;
          return ( isRaggedLevel( member.getLevel() )
              && !exposesPlaceholders() )
            || isCustomAccess( member.getHierarchy() );
        }
      };
    }

    /** Whether this set's query shows a ragged hierarchy's hidden members
     * (MDX Compatibility 1). */
    private boolean exposesPlaceholders() {
      return RolapConnection.exposesPlaceholderMembers(
        constraint.getEvaluator() );
    }

    private boolean isRaggedLevel( Level level ) {
      if ( level instanceof RolapLevel ) {
        return ( (RolapLevel) level ).getHideMemberCondition()
          != RolapLevel.HideMemberCondition.Never;
      }
      // don't know if it's ragged, so assume it is.
      // should not reach here
      return true;
    }

    private boolean isCustomAccess( Hierarchy hierarchy ) {
      if ( constraint.getEvaluator() == null ) {
        return false;
      }
      Access access =
        constraint
          .getEvaluator()
          .getSchemaReader()
          .getRole()
          .getAccess( hierarchy );
      return access == Access.CUSTOM;
    }

    private Predicate memberInaccessiblePredicate() {
      if ( constraint.getEvaluator() != null ) {
        return new Predicate() {
          public boolean evaluate( Object o ) {
            Role role =
              constraint
                .getEvaluator().getSchemaReader().getRole();
            Member member = (Member) o;
            return ( member.isHidden() && !exposesPlaceholders() )
              || !role.canAccess( member );
          }
        };
      }
      return new Predicate() {
        public boolean evaluate( Object o ) {
          return ( (Member) o ).isHidden();
        }
      };
    }

    private Predicate tupleAccessiblePredicate(
      final Predicate memberInaccessible ) {
      return new Predicate() {
        @SuppressWarnings( "unchecked" )
        public boolean evaluate( Object o ) {
          return !exists( (List<Member>) o, memberInaccessible );
        }
      };
    }

    private void addLevel( TupleReader tr, CrossJoinArg arg ) {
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

      if ( arg instanceof MemberListCrossJoinArg
        && ( (MemberListCrossJoinArg) arg ).hasCalcMembers() ) {
        // only need to keep track of the members in the case
        // where there are calculated members since in that case,
        // we produce the values by enumerating through the list
        // rather than generating the values through native sql
        tr.addLevelMembers( level, mb, arg.getMembers() );
      } else {
        tr.addLevelMembers( level, mb, null );
      }
    }

    int getMaxRows() {
      return maxRows;
    }

    void setMaxRows( int maxRows ) {
      this.maxRows = maxRows;
    }
  }

  /**
   * Tests whether non-native evaluation is preferred for the given arguments.
   *
   * @param joinArg true if evaluating a cross-join; false if evaluating a single-input expression such as filter
   * @return true if <em>all</em> args prefer the interpreter
   */
  protected boolean isPreferInterpreter(
    CrossJoinArg[] args,
    boolean joinArg ) {
    for ( CrossJoinArg arg : args ) {
      if ( !arg.isPreferInterpreter( joinArg ) ) {
        return false;
      }
    }
    return true;
  }

  /**
   * disable garbage collection for test
   */
  @SuppressWarnings( { "unchecked", "rawtypes" } )
  void useHardCache( boolean hard ) {
    if ( hard ) {
      cache = new HardSmartCache();
    } else {
      cache = new StrongSmartCache();
    }
  }

  /**
   * Overrides current members in position by default members in hierarchies which are involved in this
   * filter/topcount.
   * Stores the RolapStoredMeasure into the context because that is needed to generate a cell request to constraint
   * the
   * sql.
   *
   * <p>The current context may contain a calculated measure, this measure
   * was translated into an sql condition (filter/topcount). The measure is not used to constrain the result but
   * only to
   * access the star.
   *
   * @param evaluator     Evaluation context to modify
   * @param cargs         Cross join arguments
   * @param storedMeasure Stored measure
   * @see RolapAggregationManager#makeRequest(RolapEvaluator)
   */
  protected void overrideContext(
    RolapEvaluator evaluator,
    CrossJoinArg[] cargs,
    RolapStoredMeasure storedMeasure ) {
    SchemaReader schemaReader = evaluator.getSchemaReader();
    for ( CrossJoinArg carg : cargs ) {
      RolapLevel level = carg.getLevel();
      if ( level != null ) {
        RolapHierarchy hierarchy = level.getHierarchy();

        final Member contextMember;
        if ( hierarchy.hasAll()
          || schemaReader.getRole()
          .getAccess( hierarchy ) == Access.ALL ) {
          // The hierarchy may have access restrictions.
          // If it does, calling .substitute() will retrieve an
          // appropriate LimitedRollupMember.
          contextMember =
            schemaReader.substitute( hierarchy.getAllMember() );
        } else {
          // If there is no All member on a role restricted hierarchy,
          // use a restricted member based on the set of accessible
          // root members.
          contextMember = new RestrictedMemberReader
            .MultiCardinalityDefaultMember(
            hierarchy.getMemberReader()
              .getRootMembers().get( 0 ) );
        }
        evaluator.setContext( contextMember );
      }
    }
    if ( storedMeasure != null ) {
      evaluator.setContext( storedMeasure );
    }
  }


  public interface SchemaReaderWithMemberReaderAvailable
    extends SchemaReader {
    MemberReader getMemberReader( Hierarchy hierarchy );
  }

  private static class SchemaReaderWithMemberReaderCache
    extends DelegatingSchemaReader
    implements SchemaReaderWithMemberReaderAvailable {
    private final Map<Hierarchy, MemberReader> hierarchyReaders =
      new HashMap<Hierarchy, MemberReader>();

    SchemaReaderWithMemberReaderCache( SchemaReader schemaReader ) {
      super( schemaReader );
    }

    public synchronized MemberReader getMemberReader( Hierarchy hierarchy ) {
      MemberReader memberReader = hierarchyReaders.get( hierarchy );
      if ( memberReader == null ) {
        memberReader =
          ( (RolapHierarchy) hierarchy ).createMemberReader(
            schemaReader.getRole() );
        hierarchyReaders.put( hierarchy, memberReader );
      }
      return memberReader;
    }
  }

  public void flushCache() {
    cache.clear();
  }
}
