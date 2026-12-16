/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (c) 2014-2017 Hitachi Vantara
// All rights reserved.
*/
package mondrian.olap.fun;

import mondrian.calc.Calc;
import mondrian.calc.ExpCompiler;
import mondrian.calc.IterCalc;
import mondrian.calc.TupleCollections;
import mondrian.calc.TupleIterable;
import mondrian.calc.TupleList;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.Evaluator;
import mondrian.olap.Exp;
import mondrian.olap.Hierarchy;
import mondrian.olap.Member;
import mondrian.olap.Validator;
import mondrian.olap.type.Type;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Existing keyword limits a set to what exists within the current context, ie
 * as if context members of the same dimension as the set were in the slicer.
 */
public class ExistingFunDef extends FunDefBase {

    static final ExistingFunDef instance = new ExistingFunDef();

    protected ExistingFunDef() {
      super(
          "Existing",
          "Existing <Set>",
          "Forces the set to be evaluated within the current context.",
          "Pxx");
    }

    public Type getResultType(Validator validator, Exp[] args) {
        return args[0].getType();
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final IterCalc setArg = compiler.compileIter(call.getArg(0));
        final Type myType = call.getArg(0).getType();

        return new AbstractListCalc(call, new Calc[] {setArg}) {
            public boolean dependsOn(Hierarchy hierarchy) {
                return myType.usesHierarchy(hierarchy, false);
            }

            public TupleList evaluateList(Evaluator evaluator) {
                TupleIterable setTuples = setArg.evaluateIterable(evaluator);

                TupleList result =
                    TupleCollections.createList(setTuples.getArity());
                // The same test as FunUtil.existsInTuple(tuple,
                // evaluator.getMembers(), ...), with what does not depend on
                // the tuple done once: the context member of each of the
                // tuple's hierarchies, and the check of the other context
                // members against themselves. existsInTuple did both per
                // tuple, scanning every hierarchy of the cube with
                // List.contains/indexOf; a measure calling
                // Count(EXISTING <month level>.Members) per row spent its time
                // in RolapCubeMember.equals (Wechsler BI01 Kundendashboard,
                // 2026-12-16).
                Member[] context = null;
                for (List<Member> tuple : setTuples) {
                    if (context == null) {
                        context = contextOf(tuple, evaluator);
                        if (context == null) {
                            return result;
                        }
                    }
                    if (exists(tuple, context)) {
                        result.add(tuple);
                    }
                }
                return result;
            }
        };
    }

    /**
     * The context member for each position of {@code tuple}, or null when a
     * context member of another hierarchy fails the test existsInTuple applies
     * to it (itself against itself), which empties the set.
     */
    private static Member[] contextOf(
        List<Member> tuple, Evaluator evaluator)
    {
        final List<Member> contextMembers =
            Arrays.asList(evaluator.getMembers());
        final List<Hierarchy> contextDims = getHierarchies(contextMembers);
        final List<Hierarchy> argDims = getHierarchies(tuple);
        final Member[] context = new Member[tuple.size()];
        final List<Member> checked = new ArrayList<Member>();
        for (int i = 0; i < tuple.size(); i++) {
            final int pos = contextDims.indexOf(argDims.get(i));
            context[i] = pos >= 0
                ? contextMembers.get(pos)
                : evaluator.getContext(argDims.get(i));
            checked.add(context[i]);
        }
        for (Member member : contextMembers) {
            if (checked.contains(member)
                || argDims.contains(member.getHierarchy()))
            {
                continue;
            }
            final Member own = evaluator.getContext(member.getHierarchy());
            if (!own.isOnSameHierarchyChain(member)) {
                return null;
            }
        }
        return context;
    }

    private static boolean exists(List<Member> tuple, Member[] context) {
        for (int i = 0; i < context.length; i++) {
            if (!tuple.get(i).isOnSameHierarchyChain(context[i])) {
                return false;
            }
        }
        return true;
    }

    private static List<Hierarchy> getHierarchies(final List<Member> members) {
        List<Hierarchy> hierarchies = new ArrayList<Hierarchy>(members.size());
        for (Member member : members) {
            hierarchies.add(member.getHierarchy());
        }
        return hierarchies;
    }

}
// End ExistingFunDef.java