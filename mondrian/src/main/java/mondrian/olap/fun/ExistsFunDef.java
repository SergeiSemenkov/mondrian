/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/
package mondrian.olap.fun;

import mondrian.calc.*;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.rolap.AttributeAutoExist;
import mondrian.rolap.RolapLevel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Definition of the <code>EXISTS</code> MDX function.
 *
 * @author kvu
 * @since Mar 23, 2008
 */
class ExistsFunDef extends FunDefBase
{
    static final Resolver resolver =
        new ReflectiveMultiResolver(
            "Exists",
            "Exists(<Set1>, <Set2>])",
            "Returns the the set of tuples of the first set that exist with one or more tuples of the second set.",
            new String[] {"fxxx"},
            ExistsFunDef.class);

    public ExistsFunDef(FunDef dummyFunDef)
    {
        super(dummyFunDef);
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final ListCalc listCalc1 = compiler.compileList(call.getArg(0));
        final ListCalc listCalc2 = compiler.compileList(call.getArg(1));
        final boolean rightNonEmpty = mondrian.olap.type.TypeUtil.isWithin(
            call.getArg(1).getType(), call.getArg(0).getType());

        return new AbstractListCalc(call, new Calc[] {listCalc1, listCalc2}) {
            // Sibling attribute hierarchies of one dimension, read once per query.
            private final AttributeAutoExist autoExist = new AttributeAutoExist();

            public TupleList evaluateList(Evaluator evaluator) {
                TupleList leftTuples = listCalc1.evaluateList(evaluator);
                if (leftTuples.isEmpty()) {
                    return TupleCollections.emptyList(leftTuples.getArity());
                }
                TupleList rightTuples;
                final int savepoint = evaluator.savepoint();
                try {
                    if (!rightNonEmpty) {
                        evaluator.setNonEmpty(false);
                    }
                    rightTuples = listCalc2.evaluateList(evaluator);
                } finally {
                    evaluator.restore(savepoint);
                }
                if (rightTuples.isEmpty()) {
                    return TupleCollections.emptyList(leftTuples.getArity());
                }
                TupleList result =
                    TupleCollections.createList(leftTuples.getArity());

                List<Hierarchy> leftDims = getHierarchies(leftTuples.get(0));
                List<Hierarchy> rightDims = getHierarchies(rightTuples.get(0));

                final RightIndex index =
                    new RightIndex(leftTuples, rightTuples, leftDims, rightDims);

                leftLoop:
                for (List<Member> leftTuple : leftTuples) {
                    for (List<Member> rightTuple : index.candidates(leftTuple)) {
                        if (existsInTuple(leftTuple, rightTuple,
                            leftDims, rightDims, null)
                            && existTogether(
                                evaluator, autoExist, leftTuple, rightTuple))
                        {
                            result.add(leftTuple);
                            continue leftLoop;
                        }
                    }
                }
                return result;
            }
        };
    }

    /**
     * The right tuples that can match a left one, looked up by the members of
     * the hierarchies both sides have. Every pair of tuples was compared: a DAX
     * KEEPFILTERS over 1,560 products took 15 seconds (until engine .141).
     *
     * <p>Two members of one level are on the same chain only when they are the
     * same, so such a hierarchy is part of the key. One with members of several
     * levels, calculated members or a parent-child level is not: its members
     * are left to the comparison, which every candidate still goes through.
     */
    private static class RightIndex {
        private final List<Integer> leftColumns = new ArrayList<Integer>();
        private final Iterable<List<Member>> all;
        private Map<List<String>, List<List<Member>>> byKey;

        RightIndex(
            TupleList left,
            TupleList right,
            List<Hierarchy> leftHierarchies,
            List<Hierarchy> rightHierarchies)
        {
            all = right;
            if ((long) left.size() * right.size() < 1000) {
                return;
            }
            final List<Integer> rightColumns = new ArrayList<Integer>();
            for (int l = 0; l < leftHierarchies.size(); l++) {
                final int r = rightHierarchies.indexOf(leftHierarchies.get(l));
                if (r >= 0) {
                    final Level level = left.get(l, 0).getLevel();
                    if (level instanceof RolapLevel
                        && !((RolapLevel) level).isParentChild()
                        && isOfLevel(left, l, level)
                        && isOfLevel(right, r, level))
                    {
                        leftColumns.add(l);
                        rightColumns.add(r);
                    }
                }
            }
            if (leftColumns.isEmpty()) {
                return;
            }
            byKey = new HashMap<List<String>, List<List<Member>>>();
            for (List<Member> tuple : right) {
                final List<String> key = key(tuple, rightColumns);
                List<List<Member>> tuples = byKey.get(key);
                if (tuples == null) {
                    tuples = new ArrayList<List<Member>>();
                    byKey.put(key, tuples);
                }
                tuples.add(tuple);
            }
        }

        Iterable<List<Member>> candidates(List<Member> leftTuple) {
            if (byKey == null) {
                return all;
            }
            final List<List<Member>> tuples =
                byKey.get(key(leftTuple, leftColumns));
            return tuples == null
                ? Collections.<List<Member>>emptyList() : tuples;
        }

        private static boolean isOfLevel(
            TupleList tuples, int column, Level level)
        {
            for (int i = 0; i < tuples.size(); i++) {
                final Member member = tuples.get(column, i);
                if (member.isCalculated() || !level.equals(member.getLevel())) {
                    return false;
                }
            }
            return true;
        }

        private static List<String> key(
            List<Member> tuple, List<Integer> columns)
        {
            final List<String> key = new ArrayList<String>(columns.size());
            for (int column : columns) {
                key.add(tuple.get(column).getUniqueName());
            }
            return key;
        }
    }

    /**
     * Every member of the left tuple exists in the dimension table with every member of the right
     * tuple from another hierarchy of its dimension: SSAS's auto-exist, which the attribute model
     * needs, every attribute being a hierarchy of its own.
     */
    private static boolean existTogether(
        Evaluator evaluator,
        AttributeAutoExist autoExist,
        List<Member> leftTuple,
        List<Member> rightTuple)
    {
        for (Member left : leftTuple) {
            for (Member right : rightTuple) {
                if (!autoExist.exist(evaluator, left, right)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<Hierarchy> getHierarchies(final List<Member> members)
    {
        List<Hierarchy> hierarchies = new ArrayList<Hierarchy>();
        for (Member member : members) {
            hierarchies.add(member.getHierarchy());
        }
        return hierarchies;
    }

}

// End ExistsFunDef.java
