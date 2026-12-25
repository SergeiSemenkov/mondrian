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
import mondrian.rolap.AggregatedSetMember;
import mondrian.rolap.RolapCubeMember;
import mondrian.rolap.RolapLevel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Existing keyword limits a set to what exists within the current context, ie
 * as if context members of the same dimension as the set were in the slicer.
 */
public class ExistingFunDef extends FunDefBase {

    static final ExistingFunDef instance = new ExistingFunDef();

    /** EXISTING calls and the evaluations behind them, for tests (engine .127). */
    static final java.util.concurrent.atomic.AtomicLong CALLS =
        new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong EVALUATIONS =
        new java.util.concurrent.atomic.AtomicLong();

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

        // The result depends on the context of the set's own hierarchies and
        // on whatever the set expression itself depends on.
        final AbstractListCalc compute =
            new AbstractListCalc(call, new Calc[] {setArg}) {
            public boolean dependsOn(Hierarchy hierarchy) {
                return myType.usesHierarchy(hierarchy, false)
                    || setArg.dependsOn(hierarchy);
            }

            public TupleList evaluateList(Evaluator evaluator) {
                EVALUATIONS.incrementAndGet();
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
                PositionCheck[] checks = null;
                for (List<Member> tuple : setTuples) {
                    if (checks == null) {
                        Member[] context = contextOf(tuple, evaluator);
                        if (context == null) {
                            return result;
                        }
                        checks = new PositionCheck[context.length];
                        for (int i = 0; i < context.length; i++) {
                            checks[i] = new PositionCheck(context[i]);
                        }
                    }
                    if (exists(tuple, checks)) {
                        result.add(tuple);
                    }
                }
                return result;
            }
        };

        // Engine .127: the result is kept in the query's expression cache
        // (as Cache() does), keyed by the context members of exactly the
        // hierarchies it depends on. A calculated measure that asks
        // Count/Tail/Head(EXISTING <level>.Members) several times per cell,
        // over 1,200 cells whose context of that level's hierarchy is the
        // same, evaluated the set and the test every time (BI01
        // Kundendashboard, JFR 2026-12-21). Not with a compound slicer in
        // the context: contextOf checks other hierarchies' context members
        // too, and only a compound slicer member can fail that check.
        final mondrian.olap.Evaluator compileEvaluator =
            compiler.getEvaluator();
        final mondrian.olap.ExpCacheDescriptor descriptor =
            compileEvaluator == null
                ? null
                : new mondrian.olap.ExpCacheDescriptor(
                    call, compute, compileEvaluator);
        // The cached list is shared: hand out a copy only to a caller that
        // needs a list it can change (Count, Tail, Head, Item read it).
        final boolean mutable = mutableRequired(compiler);
        final Set<Hierarchy> hierarchies =
            AggregatedExpression.hierarchies(call.getArg(0));
        return new AbstractListCalc(call, new Calc[] {setArg}, mutable) {
            public boolean dependsOn(Hierarchy hierarchy) {
                return compute.dependsOn(hierarchy);
            }

            public TupleList evaluateList(Evaluator evaluator) {
                CALLS.incrementAndGet();
                if (hierarchies == null) {
                    return existing(evaluator);
                }
                // Engine .141: beneath a query's Aggregate(<set>) member the
                // context is that set.
                int savepoint = -1;
                try {
                    for (Hierarchy hierarchy : hierarchies) {
                        final Member member =
                            AggregatedSetMember.contextMember(
                                evaluator, hierarchy);
                        if (member != evaluator.getContext(hierarchy)) {
                            if (savepoint < 0) {
                                savepoint = evaluator.savepoint();
                            }
                            evaluator.setContext(member);
                        }
                    }
                    return existing(evaluator);
                } finally {
                    if (savepoint >= 0) {
                        evaluator.restore(savepoint);
                    }
                }
            }

            private TupleList existing(Evaluator evaluator) {
                if (descriptor == null || hasCompoundSlicer(evaluator)) {
                    return compute.evaluateList(evaluator);
                }
                final TupleList cached =
                    (TupleList) evaluator.getCachedResult(descriptor);
                if (!mutable) {
                    return cached;
                }
                final TupleList copy =
                    TupleCollections.createList(cached.getArity());
                copy.addAll(cached);
                return copy;
            }
        };
    }

    /** Whether the caller accepts nothing but a list it may change. */
    private static boolean mutableRequired(ExpCompiler compiler) {
        final List<mondrian.calc.ResultStyle> styles =
            compiler.getAcceptableResultStyles();
        if (styles == null) {
            return true;
        }
        for (mondrian.calc.ResultStyle style : styles) {
            if (style != mondrian.calc.ResultStyle.MUTABLE_LIST) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasCompoundSlicer(Evaluator evaluator) {
        for (Member m : evaluator.getMembers()) {
            if (m instanceof mondrian.rolap.RolapResult.CompoundSlicerRolapMember) {
                return true;
            }
        }
        return false;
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

    private static boolean exists(List<Member> tuple, PositionCheck[] checks) {
        for (int i = 0; i < checks.length; i++) {
            if (!checks[i].passes(tuple.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code member.isOnSameHierarchyChain(context)} for one position of the
     * set, with what depends only on the context member worked out once
     * (engine .127). A measure that evaluates EXISTING over a level of 1,200
     * members several times per cell walked two parent chains per member
     * (BI01 Kundendashboard, JFR 2026-12-21).
     *
     * <p>The short cuts apply only to plain, stored members
     * ({@link RolapCubeMember} itself, not calculated, not a compound slicer)
     * of the context's own hierarchy when that hierarchy has no parent-child
     * level; everything else takes the general test. Within such a hierarchy
     * a parent is on a shallower level than its child and every member
     * descends from the All member, so:
     * <ul>
     *   <li>context is the All member: every member passes;
     *   <li>member on the context's level: passes if it is the context;
     *   <li>member above it: passes if it is one of the context's ancestors;
     *   <li>member below it: passes if its ancestor on the context's level
     *       is the context.
     * </ul>
     */
    static final class PositionCheck {
        private final Member context;
        private final boolean fast;
        private final boolean all;
        private final int depth;
        private final Hierarchy hierarchy;
        private Set<String> ancestors;

        PositionCheck(Member context) {
            this.context = context;
            this.hierarchy = context.getHierarchy();
            this.fast = plain(context) && !hasParentChildLevel(hierarchy);
            this.all = fast && context.isAll();
            this.depth = fast ? context.getLevel().getDepth() : -1;
        }

        boolean passes(Member member) {
            if (!fast || !plain(member) || member.getHierarchy() != hierarchy) {
                return member.isOnSameHierarchyChain(context);
            }
            if (all) {
                return true;
            }
            final int d = member.getLevel().getDepth();
            if (d == depth) {
                return member.equals(context);
            }
            if (d < depth) {
                return ancestors().contains(member.getUniqueName());
            }
            Member m = member;
            while (m != null && m.getLevel().getDepth() > depth) {
                m = m.getParentMember();
            }
            return m != null
                && m.getLevel().getDepth() == depth
                && m.equals(context);
        }

        private Set<String> ancestors() {
            if (ancestors == null) {
                Set<String> names = new HashSet<String>();
                for (Member m = context.getParentMember(); m != null;
                     m = m.getParentMember())
                {
                    names.add(m.getUniqueName());
                }
                ancestors = names;
            }
            return ancestors;
        }

        private static boolean plain(Member m) {
            return m.getClass() == RolapCubeMember.class
                && !m.isCalculated()
                && m.getLevel() != null;
        }

        private static boolean hasParentChildLevel(Hierarchy h) {
            for (mondrian.olap.Level level : h.getLevels()) {
                if (level instanceof RolapLevel
                    && ((RolapLevel) level).isParentChild())
                {
                    return true;
                }
            }
            return false;
        }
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