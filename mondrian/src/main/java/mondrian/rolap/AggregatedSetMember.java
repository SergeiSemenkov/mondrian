/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Sergei Semenkov
// All rights reserved.
*/
package mondrian.rolap;

import mondrian.calc.*;
import mondrian.calc.impl.*;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.olap.fun.AggregateFunDef;
import mondrian.olap.fun.ParenthesesFunDef;
import mondrian.olap.type.ScalarType;

import java.util.*;

/**
 * The context member that stands for a whole set while a calculated measure is
 * evaluated over it: <code>Aggregate({CA, WA}, [Measures].[Ratio])</code> is
 * the ratio of the two states together, not the sum of two ratios.
 *
 * <p>It behaves as a query's own <code>[Store].[x] AS Aggregate({CA, WA})</code>
 * does under a calculated measure: the measure's formula is expanded first, and
 * every stored measure it reads is aggregated over the set with that measure's
 * own aggregator. A formula that moves a hierarchy of the set itself (a share
 * of [All Stores]) replaces the set there, as it replaces any coordinate; the
 * set is then what its tuples say about the other hierarchies.
 */
public class AggregatedSetMember extends RolapCalculatedMember {

    private static final Calc VALUE =
        new ValueCalc(new DummyExp(new ScalarType()));

    /** Only what {@link RolapCalculatedMember} reads of it: no solve order. */
    private static final Formula FORMULA =
        new Formula(
            new Id(new Id.NameSegment("$AggregatedSet")),
            Literal.nullValue, new MemberProperty[0]);

    /** The set, and the members that stand for it, one per hierarchy. */
    private static class Group {
        final TupleList list;
        final AggregatedSetMember[] members;

        Group(TupleList list) {
            this.list = list;
            this.members = new AggregatedSetMember[list.getArity()];
            final List<Member> first = list.get(0);
            for (int i = 0; i < members.length; i++) {
                members[i] = new AggregatedSetMember(
                    this, i,
                    (RolapLevel) first.get(i).getHierarchy().getLevels()[0]);
            }
        }
    }

    private final Group group;
    private final int position;
    private final Calc calc;
    /** The set's members of this hierarchy, and all their ancestors. */
    private Set<Member> members;
    private Set<Member> ancestors;

    private AggregatedSetMember(Group group, int position, RolapLevel level) {
        super(null, level, "$AggregatedSet", FORMULA);
        this.group = group;
        this.position = position;
        this.calc = new GenericCalc(new DummyExp(new ScalarType())) {
            public Object evaluate(Evaluator evaluator) {
                return aggregate(evaluator);
            }

            public Calc[] getCalcs() {
                return new Calc[0];
            }

            public boolean dependsOn(Hierarchy hierarchy) {
                return true;
            }
        };
    }

    /**
     * Evaluates an expression once, in the context of a whole set.
     *
     * @param calc Compiled scalar expression
     * @param evaluator Evaluation context; the caller restores it
     * @param list Members or tuples, at least one
     * @return Value of the expression
     */
    public static Object evaluate(
        Calc calc, Evaluator evaluator, TupleList list)
    {
        evaluator.setNonEmpty(false);
        if (list.size() == 1) {
            evaluator.setContext(list.get(0));
            return calc.evaluate(evaluator);
        }
        final Group group = group((RolapEvaluator) evaluator, list);
        for (AggregatedSetMember member : group.members) {
            evaluator.setContext(member);
        }
        return calc.evaluate(evaluator);
    }

    /**
     * What a context member stands for on a hierarchy, for EXISTING: a query's
     * <code>[Time].[x] AS Aggregate({Q1, Q2})</code> is those two quarters,
     * also on the other hierarchies of its tuples, which stay on their All
     * member. DAX puts a filter table's own filters into the context that way,
     * and EXISTING found no quarter at all beneath it.
     *
     * @param evaluator Evaluation context
     * @param hierarchy Hierarchy of the members to test
     * @return the context member, or the set in its place
     */
    public static Member contextMember(
        Evaluator evaluator, Hierarchy hierarchy)
    {
        final Member own = evaluator.getContext(hierarchy);
        if (!(evaluator instanceof RolapEvaluator)
            || own instanceof AggregatedSetMember
            || !own.isAll() && !own.isCalculated())
        {
            return own;
        }
        for (Member member : own.isCalculated()
            ? new Member[] {own} : evaluator.getMembers())
        {
            if (member instanceof AggregatedSetMember) {
                for (AggregatedSetMember m : ((AggregatedSetMember) member).group.members) {
                    // Still in the context, or a formula has moved it to All.
                    if (m.getHierarchy().equals(hierarchy)) {
                        return own;
                    }
                }
                continue;
            }
            final Exp set = aggregatedSet(member);
            if (set == null || !set.getType().usesHierarchy(hierarchy, true)) {
                continue;
            }
            final RolapEvaluator rolapEvaluator = (RolapEvaluator) evaluator;
            final TupleList list = evaluateSet(rolapEvaluator, member, set);
            if (list.isEmpty()) {
                return own;
            }
            for (AggregatedSetMember m : group(rolapEvaluator, list).members) {
                if (m.getHierarchy().equals(hierarchy)) {
                    return m;
                }
            }
        }
        return own;
    }

    /**
     * What is left of a query's <code>[Time].[x] AS Aggregate(set)</code> for a
     * measure whose cube has not every dimension of the set, for ValidMeasure:
     * the set without those dimensions, as members to put into the context.
     * Kept whole, the member aggregated the measure over tuples the measure
     * has no value at.
     *
     * @param evaluator Evaluation context, with the member in it
     * @param member Context member
     * @param unrelated Dimensions the measure's cube does not have
     * @return the members, none if the whole set is unrelated; null if the
     *     member is no such aggregate, or all of its set is related
     */
    public static List<Member> relatedMembers(
        Evaluator evaluator, Member member, Set<Dimension> unrelated)
    {
        final Exp set = aggregatedSet(member);
        if (set == null || !(evaluator instanceof RolapEvaluator)) {
            return null;
        }
        boolean found = false;
        for (Dimension dimension : unrelated) {
            if (set.getType().usesDimension(dimension, false)) {
                found = true;
                break;
            }
        }
        if (!found) {
            return null;
        }
        final TupleList list = evaluateSet((RolapEvaluator) evaluator, member, set);
        if (list.isEmpty()) {
            return null;
        }
        final List<? extends Member> tuple = list.size() == 1
            ? list.get(0)
            : Arrays.asList(group((RolapEvaluator) evaluator, list).members);
        final List<Member> related = new ArrayList<Member>();
        for (Member m : tuple) {
            if (!unrelated.contains(m.getDimension())) {
                related.add(m);
            }
        }
        return related;
    }

    /** The set of a query member that aggregates it, as when the member itself is evaluated. */
    private static TupleList evaluateSet(
        RolapEvaluator evaluator, Member member, Exp set)
    {
        final int savepoint = evaluator.savepoint();
        try {
            evaluator.setContext(member.getHierarchy().getDefaultMember());
            return ((ListCalc) evaluator.root.getCompiled(
                set, false, ResultStyle.LIST)).evaluateList(evaluator);
        } finally {
            evaluator.restore(savepoint);
        }
    }

    /** Whether a query member that aggregates a set is in the context. */
    public static boolean inContext(Evaluator evaluator) {
        for (Member member : evaluator.getMembers()) {
            if (member.isCalculated()
                && !(member instanceof AggregatedSetMember)
                && aggregatedSet(member) != null)
            {
                return true;
            }
        }
        return false;
    }

    /** The set of a query member defined as <code>Aggregate(set)</code>, or null. */
    private static Exp aggregatedSet(Member member) {
        // Not a parent-child member, which adds up its children.
        if (member.isMeasure() || !member.isCalculated()
            || member.getMemberType() != Member.MemberType.FORMULA)
        {
            return null;
        }
        Exp exp = member.getExpression();
        while (exp instanceof ResolvedFunCall
            && ((ResolvedFunCall) exp).getFunDef() instanceof ParenthesesFunDef)
        {
            exp = ((ResolvedFunCall) exp).getArg(0);
        }
        if (exp instanceof ResolvedFunCall
            && ((ResolvedFunCall) exp).getFunDef() instanceof AggregateFunDef
            && ((ResolvedFunCall) exp).getArgCount() == 1)
        {
            return ((ResolvedFunCall) exp).getArg(0);
        }
        return null;
    }

    /** One group per set and query: expression results are cached by context member. */
    private static Group group(RolapEvaluator evaluator, TupleList list) {
        final Object key = Arrays.asList(AggregatedSetMember.class, list);
        Group group = (Group) evaluator.getExecutionValue(key);
        if (group == null) {
            group = new Group(list);
            evaluator.putExecutionValue(key, group);
        }
        return group;
    }

    /** The current, stored measure over the set. */
    private Object aggregate(Evaluator evaluator) {
        final int arity = group.members.length;
        final int[] kept = new int[arity];
        int count = 0;
        for (int i = 0; i < arity; i++) {
            // This member itself has left the context to be expanded.
            if (i == position
                || evaluator.getContext(group.members[i].getHierarchy())
                    == group.members[i])
            {
                kept[count++] = i;
            }
        }
        TupleList list = group.list;
        if (count < arity) {
            final TupleList projected =
                TupleCollections.createList(count);
            final Set<List<Member>> seen = new HashSet<List<Member>>();
            for (List<Member> tuple : list) {
                final List<Member> part = new ArrayList<Member>(count);
                for (int i = 0; i < count; i++) {
                    part.add(tuple.get(kept[i]));
                }
                if (seen.add(part)) {
                    projected.add(part);
                }
            }
            list = projected;
        }
        return AggregateFunDef.AggregateCalc.aggregate(VALUE, evaluator, list);
    }

    @Override
    public Calc getCompiledExpression(RolapEvaluatorRoot root) {
        return calc;
    }

    /** Stored measures are aggregated last, whatever else is calculated. */
    @Override
    public int getSolveOrder() {
        return Integer.MIN_VALUE + 1;
    }

    @Override
    public boolean containsAggregateFunction() {
        return true;
    }

    @Override
    public boolean isCalculatedInQuery() {
        return true;
    }

    @Override
    public Exp getExpression() {
        return new DummyExp(new ScalarType());
    }

    /** EXISTING and Exists keep what belongs to any member of the set. */
    @Override
    public boolean isOnSameHierarchyChain(Member other) {
        return isOnSameHierarchyChainInternal((MemberBase) other);
    }

    @Override
    public boolean isOnSameHierarchyChainInternal(MemberBase other) {
        if (other == this) {
            return true;
        }
        if (members == null) {
            final Set<Member> above = new HashSet<Member>();
            final Set<Member> all = new HashSet<Member>();
            for (List<Member> tuple : group.list) {
                final Member member = tuple.get(position);
                if (all.add(member)) {
                    for (Member m = member.getParentMember();
                         m != null && above.add(m); m = m.getParentMember())
                    {
                        // adds the ancestors
                    }
                }
            }
            ancestors = above;
            members = all;
        }
        if (ancestors.contains(other)) {
            return true;
        }
        for (Member m = other; m != null; m = m.getParentMember()) {
            if (members.contains(m)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean equals(Object o) {
        return o == this
            || o instanceof AggregatedSetMember
            && ((AggregatedSetMember) o).position == position
            && ((AggregatedSetMember) o).group.list.equals(group.list);
    }

    @Override
    public boolean equals(OlapElement o) {
        return equals((Object) o);
    }

    @Override
    public int hashCode() {
        return super.hashCode();
    }
}

// End AggregatedSetMember.java
