/*
 *
 * // This software is subject to the terms of the Eclipse Public License v1.0
 * // Agreement, available at the following URL:
 * // http://www.eclipse.org/legal/epl-v10.html.
 * // You must accept the terms of that agreement to use this software.
 * //
 * // Copyright (C) 2001-2005 Julian Hyde
 * // Copyright (C) 2005-2020 Hitachi Vantara and others
 * // All Rights Reserved.
 * /
 *
 */

package mondrian.olap.fun.sort;

import mondrian.calc.Calc;
import mondrian.olap.Evaluator;
import mondrian.olap.Member;
import mondrian.olap.Util;
import mondrian.util.CancellationChecker;

import java.util.Arrays;
import java.util.List;

/**
 * Supports comparison of tuples, caching results such that .compare calls involving the same tuple do not result in
 * redundant evaluation.
 * <p>
 * Optimized to evaluate only the "dependent" hierarchies in a tuple.  This can reduce the total eval required
 * considerably in many cases.  For example, sorting a 3-way crossjoin on a single hierarchy's CURRENTMEMBER should not
 * require evaluation of the complete cross product.
 */

// guava cache api was marked unstable in 17.0, but is consistent with the current, stable api
@SuppressWarnings( "UnstableApiUsage" )
abstract class TupleExpMemoComparator extends TupleComparator.TupleExpComparator {
  // A plain map (engine .128): one sort runs on one thread and has at most one entry per tuple;
  // the Guava cache's locking and access-order bookkeeping showed in BI01's profile.
  final java.util.Map<List<Member>, Object> valueCache = new java.util.HashMap<>();

  private int[] dependentHierarchiesIndices;
  private int count = 0;

  TupleExpMemoComparator( Evaluator e, Calc calc, int arity ) {
    super( e, calc, arity );
  }

  // applies the Calc to a tuple, memorizing results
  protected Object eval( List<Member> key ) {
    // CellRequestQuantumExceededException (more than mondrian.result.limit batched cells) goes
    // straight up: the batched cells are loaded and the sort runs again.
    Object value = valueCache.get( key );
    if ( value == null ) {
      value = evaluateCalc( key );
      valueCache.put( key, value );
    }
    return value;
  }

  private List<Member> dependentMembers( List<Member> tuple ) {
    getDependentHierarchiesIndices( tuple );
    final List<Member> members = new java.util.ArrayList<>( dependentHierarchiesIndices.length );
    for ( int i : dependentHierarchiesIndices ) {
      members.add( tuple.get( i ) );
    }
    return members;
  }

  private void getDependentHierarchiesIndices( List<Member> tuple ) {
    if ( dependentHierarchiesIndices == null ) {
      dependentHierarchiesIndices = new int[ tuple.size() ];
      int curPos = 0;
      for ( int i = 0; i < tuple.size(); i++ ) {
        if ( calc.dependsOn( tuple.get( i ).getHierarchy() ) ) {
          dependentHierarchiesIndices[ curPos++ ] = i;
        }
      }
      dependentHierarchiesIndices = Arrays.copyOf( dependentHierarchiesIndices, curPos );
    }
  }

  public int compare( List<Member> a1, List<Member> a2 ) {
    CancellationChecker.checkCancelOrTimeout( count++,
      evaluator.getQuery().getStatement().getCurrentExecution() );
    List<Member> a1Members = dependentMembers( a1 );
    List<Member> a2Members = dependentMembers( a2 );
    // before doing any eval, first check whether the lists are equal.
    // nonEqualCompare can be much more expensive.
    return Sorter.listEquals( a1Members, a2Members ) ? 0
      : nonEqualCompare( a1Members, a2Members );
  }

  /**
   * If a strict check of list equality fails, nonEqualCompare will be checked.
   */
  protected abstract int nonEqualCompare( List<Member> eval, List<Member> eval1 );

  private Object evaluateCalc( List<Member> tuple ) {
    evaluator.setContext( tuple );
    Object val = calc.evaluate( evaluator );
    return val == null ? Util.nullValue : val;
  }

  static class BreakTupleComparator extends TupleExpMemoComparator {
    BreakTupleComparator( Evaluator e, Calc calc, int arity ) {
      super( e, calc, arity );
    }

    @Override protected int nonEqualCompare( List<Member> a1, List<Member> a2 ) {
      return Sorter.compareValues( eval( a1 ), eval( a2 ) );
    }
  }
}
