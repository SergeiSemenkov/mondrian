/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2002-2005 Julian Hyde
// Copyright (C) 2005-2020 Hitachi Vantara and others
// All Rights Reserved.
*/

package mondrian.olap.fun;

import mondrian.calc.Calc;
import mondrian.calc.ExpCompiler;
import mondrian.calc.IntegerCalc;
import mondrian.calc.ListCalc;
import mondrian.calc.ResultStyle;
import mondrian.calc.TupleCollections;
import mondrian.calc.TupleList;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.calc.impl.DelegatingTupleList;
import mondrian.calc.impl.UnaryTupleList;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.Evaluator;
import mondrian.olap.Exp;
import mondrian.olap.FunDef;
import mondrian.olap.Hierarchy;
import mondrian.olap.Literal;
import mondrian.olap.Member;
import mondrian.olap.NativeEvaluator;
import mondrian.olap.SchemaReader;
import mondrian.olap.fun.sort.Sorter;

import java.util.AbstractList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static mondrian.olap.fun.sort.Sorter.partiallySortTuples;

/**
 * Definition of the <code>TopCount</code> and <code>BottomCount</code> MDX builtin functions.
 *
 * @author jhyde
 * @since Mar 23, 2006
 */
class TopBottomCountFunDef extends FunDefBase {
  /** Also what equals the last one: DAX's TOPN (engine .142). */
  private static final String TIES = "TIES";

  boolean top;

  static final MultiResolver TopCountResolver =
    new MultiResolver(
      "TopCount",
      "TopCount(<Set>, <Count>[, <Numeric Expression>[, TIES]])",
      "Returns a specified number of items from the top of a set, optionally ordering the set first.",
      new String[] { "fxxnn", "fxxn", "fxxnny" } ) {
      public String[] getReservedWords() {
        return new String[] { TIES };
      }

      protected FunDef createFunDef( Exp[] args, FunDef dummyFunDef ) {
        return new TopBottomCountFunDef( dummyFunDef, true );
      }
    };

  static final MultiResolver BottomCountResolver =
    new MultiResolver(
      "BottomCount",
      "BottomCount(<Set>, <Count>[, <Numeric Expression>[, TIES]])",
      "Returns a specified number of items from the bottom of a set, optionally ordering the set first.",
      new String[] { "fxxnn", "fxxn", "fxxnny" } ) {
      public String[] getReservedWords() {
        return new String[] { TIES };
      }

      protected FunDef createFunDef( Exp[] args, FunDef dummyFunDef ) {
        return new TopBottomCountFunDef( dummyFunDef, false );
      }
    };

  public TopBottomCountFunDef( FunDef dummyFunDef, final boolean top ) {
    super( dummyFunDef );
    this.top = top;

  }

  public Calc compileCall( final ResolvedFunCall call, ExpCompiler compiler ) {
    // Compile the member list expression. Ask for a mutable list, because
    // we're going to sort it later.
    final ListCalc listCalc =
      compiler.compileList( call.getArg( 0 ), true );
    final IntegerCalc integerCalc =
      compiler.compileInteger( call.getArg( 1 ) );
    final Calc orderCalc =
      call.getArgCount() > 2
        ? compiler.compileScalar( call.getArg( 2 ), true )
        : null;
    final int arity = call.getType().getArity();
    final boolean ties = call.getArgCount() > 3;
    if ( ties && !TIES.equalsIgnoreCase( String.valueOf( ( (Literal) call.getArg( 3 ) ).getValue() ) ) ) {
      throw newEvalException( call.getFunDef(), "Allowed values are: {" + TIES + "}" );
    }
    return new AbstractListCalc(
      call,
      new Calc[] { listCalc, integerCalc, orderCalc } ) {
      public TupleList evaluateList( Evaluator evaluator ) {
        // Use a native evaluator, if more efficient.
        // TODO: Figure this out at compile time.
        SchemaReader schemaReader = evaluator.getSchemaReader();
        NativeEvaluator nativeEvaluator =
          schemaReader.getNativeSetEvaluator(
            call.getFunDef(), call.getArgs(), evaluator, this );
        if ( nativeEvaluator != null ) {
          final TupleList nativeList =
            (TupleList) nativeEvaluator.execute( ResultStyle.LIST );
          if ( !ties ) {
            return nativeList;
          }
          // SQL was asked for one more than the limit. Only where that one
          // equals the last does the set have to be read, for the others.
          final int limit = integerCalc.evaluateInteger( evaluator );
          if ( nativeList.size() <= limit ) {
            return nativeList;
          }
          if ( limit <= 0 || !tiedAfter( evaluator, nativeList, limit ) ) {
            return nativeList.subList( 0, Math.max( limit, 0 ) ).cloneList( -1 );
          }
        }

        int n = integerCalc.evaluateInteger( evaluator );
        if ( n == 0 || n == mondrian.olap.fun.FunUtil.IntegerNull ) {
          return TupleCollections.emptyList( arity );
        }

        TupleList list = listCalc.evaluateList( evaluator );
        assert list.getArity() == arity;
        if ( list.isEmpty() ) {
          return list;
        }

        if ( orderCalc == null ) {
          // REVIEW: Why require "instanceof AbstractList"?
          if ( list instanceof AbstractList && list.size() <= n ) {
            return list;
          } else if ( top ) {
            return list.subList( 0, n );
          } else {
            return list.subList( list.size() - n, list.size() );
          }
        }

        if ( ties && n < list.size() ) {
          return withTies( evaluator, list, n );
        }
        return partiallySortList(
          evaluator, list, hasHighCardDimension( list ),
          Math.min( n, list.size() ) );
      }

      /** Whether the tuple after the limit has the value of the last one within it. */
      private boolean tiedAfter( Evaluator evaluator, TupleList sorted, int n ) {
        // All of them, so that one statement loads what the result shows.
        final Calc[] keys = { orderCalc };
        Object[] last = null;
        Object[] next = null;
        for ( int i = 0; i <= n; i++ ) {
          last = next;
          next = Ties.values( evaluator, sorted.get( i ), keys );
        }
        return Ties.equal( last, next );
      }

      private TupleList withTies( Evaluator evaluator, TupleList list, int n ) {
        // Sorting may reorder the list, or leave it: keep it as it was.
        final TupleList all = list.cloneList( -1 );
        final TupleList sorted =
          partiallySortList( evaluator, list, hasHighCardDimension( list ), n + 1 );
        final TupleList result = sorted.subList( 0, n ).cloneList( -1 );
        if ( !tiedAfter( evaluator, sorted, n ) ) {
          return result;
        }
        final Calc[] keys = { orderCalc };
        final Object[] last = Ties.values( evaluator, sorted.get( n ), keys );
        final Set<List<Member>> kept = new HashSet<List<Member>>( result );
        for ( List<Member> tuple : all ) {
          if ( !kept.contains( tuple )
            && Ties.equal( last, Ties.values( evaluator, tuple, keys ) ) ) {
            result.add( tuple );
          }
        }
        return result;
      }

      private TupleList partiallySortList(
        Evaluator evaluator,
        TupleList list,
        boolean highCard,
        int n ) {
        assert list.size() > 0;
        assert n <= list.size();
        if ( highCard ) {
          // sort list in chunks, collect the results
          final int chunkSize = 6400; // what is this really?
          TupleList allChunkResults = TupleCollections.createList(
            arity );
          for ( int i = 0, next; i < list.size(); i = next ) {
            next = Math.min( i + chunkSize, list.size() );
            final TupleList chunk = list.subList( i, next );
            TupleList chunkResult =
              partiallySortList(
                evaluator, chunk, false, n );
            allChunkResults.addAll( chunkResult );
          }
          // one last sort, to merge and cull
          return partiallySortList(
            evaluator, allChunkResults, false, n );
        }

        // normal case: no need for chunks
        final int savepoint = evaluator.savepoint();
        try {
          switch ( list.getArity() ) {
            case 1:
              final List<Member> members =
                Sorter.partiallySortMembers(
                  evaluator.push(),
                  list.slice( 0 ),
                  orderCalc, n, top );
              return new UnaryTupleList( members );
            default:
              final List<List<Member>> tuples =
                partiallySortTuples(
                  evaluator.push(),
                  list,
                  orderCalc, n, top );
              return new DelegatingTupleList(
                list.getArity(),
                tuples );
          }
        } finally {
          evaluator.restore( savepoint );
        }
      }

      public boolean dependsOn( Hierarchy hierarchy ) {
        return anyDependsButFirst( getCalcs(), hierarchy );
      }

      private boolean hasHighCardDimension( TupleList l ) {
        final List<Member> trial = l.get( 0 );
        for ( Member m : trial ) {
          if ( m.getHierarchy().getDimension().isHighCardinality() ) {
            return true;
          }
        }
        return false;
      }
    };
  }
}

// End TopBottomCountFunDef.java
