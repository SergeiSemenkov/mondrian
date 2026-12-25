/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (c) 2002-2017 Hitachi Vantara..
// Copyright (C) 2021-2025 Sergei Semenkov
// All rights reserved.
*/
package mondrian.olap.fun;

import mondrian.calc.*;
import mondrian.calc.impl.*;
import mondrian.mdx.MemberExpr;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.olap.Role.RollupPolicy;
import mondrian.rolap.AggregatedSetMember;
import mondrian.rolap.RolapAggregator;
import mondrian.rolap.RolapEvaluator;
import mondrian.rolap.RolapHierarchy;

import org.eigenbase.util.property.IntegerProperty;

import java.util.*;

/**
 * Definition of the <code>AGGREGATE</code> MDX function.
 *
 * @author jhyde
 * @since 2005/8/14
 */
public class AggregateFunDef extends AbstractAggregateFunDef {

    private static final String TIMING_NAME =
        AggregateFunDef.class.getSimpleName();
    static final ReflectiveMultiResolver resolver =
        new ReflectiveMultiResolver(
            "Aggregate", "Aggregate(<Set>[, <Numeric Expression>])",
            "Returns a calculated value using the appropriate aggregate function, based on the context of the query.",
            new String[]{"fnx", "fnxn"},
            AggregateFunDef.class);

    /**
     * Creates an AggregateFunDef.
     *
     * @param dummyFunDef Dummy function
     */
    public AggregateFunDef(FunDef dummyFunDef) {
        super(dummyFunDef);
    }

    private Member getMember(Exp exp) {
        if (exp instanceof MemberExpr) {
            Member m = ((MemberExpr)exp).getMember();
            if (m.isMeasure() && !m.isCalculated()) {
                return m;
            }
        }
        // Not a base measure: see AggregateCalc.evaluateExpression.
        return null;
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final ListCalc listCalc = compiler.compileList(call.getArg(0));
        final Calc calc =
            call.getArgCount() > 1
                ? compiler.compileScalar(call.getArg(1), true)
                : new ValueCalc(call);
        final Member member =
            call.getArgCount() > 1 ? getMember(call.getArg(1)) : null;
        return new AggregateCalc(call, listCalc, calc, member);
    }

    public static class AggregateCalc extends GenericCalc {
        private final ListCalc listCalc;
        private final Calc calc;
        private final Member member;

        /**
         * What an expression other than a stored measure reads; worked out at
         * the first evaluation, when every formula of the query is resolved.
         */
        private volatile AggregatedExpression expression;

        /** How the set is defined, when SQL can say it by its definition; else null. */
        private final TupleFilterDefinition definition;

        public AggregateCalc(
            Exp exp, ListCalc listCalc, Calc calc, Member member)
        {
            super(exp, new Calc[]{listCalc, calc});
            this.listCalc = listCalc;
            this.calc = calc;
            this.member = member;
            this.definition =
                exp instanceof ResolvedFunCall
                && ((ResolvedFunCall) exp).getArgCount() > 0
                    ? TupleFilterDefinition.of(((ResolvedFunCall) exp).getArg(0))
                    : null;
        }

        /**
         * Tuples from which on an aggregation over a set of known definition is written into
         * SQL by that definition (mondrian.rolap.tupleSubqueryMinTuples, default 100; 0 turns
         * it off). Below it the tuples themselves are short enough, and cache better.
         */
        static int tupleSubqueryMinTuples() {
            String value = MondrianProperties.instance()
                .getProperty("mondrian.rolap.tupleSubqueryMinTuples");
            try {
                return value == null || value.trim().isEmpty()
                    ? 100 : Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                return 100;
            }
        }

        public AggregateCalc(Exp exp, ListCalc listCalc, Calc calc) {
            this(exp, listCalc, calc, null);
        }

        public Object evaluate(Evaluator evaluator) {
            evaluator.getTiming().markStart(TIMING_NAME);
            final int savepoint = evaluator.savepoint();
            try {
                TupleList list = evaluateCurrentList(listCalc, evaluator);
                // Not under a role that restricts a hierarchy of the set: the
                // definition, in SQL, would find the members it hides too.
                if (definition != null && !isRestricted(evaluator, list)) {
                    int min = tupleSubqueryMinTuples();
                    if (min > 0 && list.size() >= min) {
                        list = new mondrian.calc.impl.DefinedTupleList(
                            list.getArity(), list, definition);
                    }
                }
                if (member != null) {
                    evaluator.setContext(member);
                } else if (evaluator instanceof RolapEvaluator
                    && exp instanceof ResolvedFunCall
                    && ((ResolvedFunCall) exp).getArgCount() > 1)
                {
                    return evaluateExpression(evaluator, list);
                }
                return aggregate(calc, evaluator, list);
            } finally {
                evaluator.restore(savepoint);
                evaluator.getTiming().markEnd(TIMING_NAME);
            }
        }

        /**
         * A calculated measure, or another expression over measures, is
         * evaluated once for the whole set, each stored measure it reads being
         * aggregated by its own aggregator. Until engine .141 the aggregator
         * was that of the context's measure, the cube's default: a sum added
         * up ratios and distinct counts member by member, and a distinct count
         * answered with the default measure instead of the expression.
         *
         * <p>An expression that reads the current member of the set's own
         * hierarchy (a prior year, over a set of years) has no answer for the
         * set as a whole; it is still added up, member by member.
         */
        private Object evaluateExpression(Evaluator evaluator, TupleList list) {
            AggregatedExpression reads = expression;
            if (reads == null) {
                final ResolvedFunCall call = (ResolvedFunCall) exp;
                reads = new AggregatedExpression(call.getArg(0), call.getArg(1));
                expression = reads;
            }
            if (!reads.readsMeasure) {
                return aggregate(calc, evaluator, list);
            }
            if (list.size() == 0) {
                return Util.nullValue;
            }
            if (list.size() == 1 || !reads.readsCurrentMember) {
                return AggregatedSetMember.evaluate(calc, evaluator, list);
            }
            evaluator.setNonEmpty(false);
            return RolapAggregator.Sum.aggregate(evaluator, list, calc);
        }

        /**
         * Computes an expression for each element of a list, and aggregates
         * the result according to the evaluation context's current aggregation
         * strategy.
         *
         * @param calc Compiled expression to evaluate a scalar
         * @param evaluator Evaluation context
         * @param tupleList List of members or tuples
         * @return Aggregated result
         */
        public static Object aggregate(
            Calc calc,
            Evaluator evaluator,
            TupleList tupleList)
        {
            Aggregator aggregator =
                (Aggregator) evaluator.getProperty(
                    Property.AGGREGATION_TYPE.name, null);
            if (aggregator == null) {
                throw newEvalException(
                    null,
                    "Could not find an aggregator in the current evaluation context");
            }
            Aggregator rollup = aggregator.getRollup();
            if (rollup == null) {
                throw newEvalException(
                    null,
                    "Don't know how to rollup aggregator '" + aggregator + "'");
            }

            // Will always use aggregate lists
            if (aggregator != RolapAggregator.DistinctCount
                && aggregator != RolapAggregator.Avg)
            {
                final int savepoint = evaluator.savepoint();
                try {
                    evaluator.setNonEmpty(false);
                    final Object o =
                        rollup.aggregate(
                            evaluator, tupleList, calc);
                    return o;
                } finally {
                    evaluator.restore(savepoint);
                }
            }

            // All that follows is logic for distinct count. It's not like the
            // other aggregators.
            final TupleList unrestricted = tupleList;
            tupleList = visibleToRole(evaluator, tupleList);
            // An empty set aggregates to an empty cell, as Sum's rollup gives.
            // DoubleNull is FunUtil's internal marker for "no value" among
            // doubles; returned as the cell's value it reached clients as the
            // number 1.2345E-8.
            if (tupleList.size() == 0) {
                return Util.nullValue;
            }

            // Optimize the list
            // E.g.
            // List consists of:
            //  (Gender.[All Gender], [Product].[All Products]),
            //  (Gender.[F], [Product].[Drink]),
            //  (Gender.[M], [Product].[Food])
            // Can be optimized to:
            //  (Gender.[All Gender], [Product].[All Products])
            //
            // Similar optimization can also be done for list of members.

            boolean unlimitedIn  = false;
            if (evaluator instanceof RolapEvaluator) {
                unlimitedIn =
                    ((RolapEvaluator) evaluator).getDialect()
                        .supportsUnlimitedValueList();
            }
            boolean tupleSizeWithinInListSize =
                tupleList.size()
                    <= MondrianProperties.instance().MaxConstraints.get();
            if (unlimitedIn || tupleSizeWithinInListSize
                || tupleList instanceof mondrian.calc.impl.DefinedTupleList)
            {
                // A list of known definition is written into SQL by that
                // definition, whatever its size.
                // If the DBMS does not have an upper limit on IN list
                // predicate size, then don't attempt any list
                // optimization, since the current algorithm is
                // very slow.  May want to revisit this if someone
                // improves the algorithm.
            } else {
                tupleList = optimizeTupleList(evaluator, tupleList, true);
            }

            // Can't aggregate distinct-count values in the same way
            // which is used for other types of aggregations. To evaluate a
            // distinct-count across multiple members, we need to gather
            // the members together, then evaluate the collection of
            // members all at once. To do this, we postpone evaluation,
            // and create a lambda function containing the members.
            Evaluator evaluator2 =
                evaluator.pushAggregation(tupleList);
            if (tupleList != unrestricted) {
                markRoleTotals(evaluator2, unrestricted);
            }
            // cancel nonEmpty context
            evaluator2.setNonEmpty(false);
            return evaluator2.evaluateCurrent();
        }

        /**
         * Analyzes a list of tuples and determines if the list can
         * be safely optimized. If a member of the tuple list is on
         * a hierarchy for which a rollup policy of PARTIAL is set,
         * it is not safe to optimize that list.
         */
        private static boolean canOptimize(
            Evaluator evaluator,
            TupleList tupleList)
        {
            // If members of this hierarchy are controlled by a role, we
            // cannot safely optimize the tuples list as it might end up
            // rolling up to the parent while not all children are actually
            // accessible. That holds for every rollup policy: under "full" the
            // parent's value is everybody's, not that of the set.
            return !isRestricted(evaluator, tupleList);
        }

        /** Whether the evaluator's role restricts a hierarchy of the list. */
        private static boolean isRestricted(
            Evaluator evaluator,
            TupleList tupleList)
        {
            if (tupleList.size() > 0) {
                final Role role = evaluator.getSchemaReader().getRole();
                for (Member member : tupleList.get(0)) {
                    if (role.getAccess(member.getHierarchy())
                        == Access.CUSTOM)
                    {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * An All member the role sees in part is still no move of the cell: a
         * subselect on its hierarchy holds for the members it became, as it
         * does for All without a role.
         */
        private static void markRoleTotals(
            Evaluator evaluator,
            TupleList tupleList)
        {
            if (!(evaluator instanceof RolapEvaluator)) {
                return;
            }
            for (int i = 0; i < tupleList.getArity(); i++) {
                boolean all = true;
                for (List<Member> tuple : tupleList) {
                    if (!tuple.get(i).isAll()) {
                        all = false;
                        break;
                    }
                }
                if (all) {
                    ((RolapEvaluator) evaluator).markRoleRollup(
                        tupleList.get(0).get(i).getHierarchy());
                }
            }
        }

        /**
         * The list with every member that stands for more than the role sees
         * replaced by the members it does see. A distinct count is not
         * evaluated member by member: the members' keys become one SQL
         * condition, and the key of [All Departments] is no condition at all.
         * Under rollupPolicy "partial" a sum over that member adds up what the
         * role sees; the distinct count was everybody's until engine .132.
         * Under "hidden" such a member has no value, and is left out.
         */
        private static TupleList visibleToRole(
            Evaluator evaluator,
            TupleList tupleList)
        {
            if (!isRestricted(evaluator, tupleList)) {
                return tupleList;
            }
            final Role role = evaluator.getSchemaReader().getRole();
            final int arity = tupleList.getArity();
            final Role.HierarchyAccess[] details =
                new Role.HierarchyAccess[arity];
            final List<Member> first = tupleList.get(0);
            for (int i = 0; i < arity; i++) {
                final Hierarchy hierarchy = first.get(i).getHierarchy();
                if (role.getAccess(hierarchy) == Access.CUSTOM) {
                    final Role.HierarchyAccess access =
                        role.getAccessDetails(hierarchy);
                    if (access.getRollupPolicy() != RollupPolicy.FULL) {
                        details[i] = access;
                    }
                }
            }
            final Map<Member, List<Member>> visible =
                new HashMap<Member, List<Member>>();
            final TupleList result =
                TupleCollections.createList(arity, tupleList.size());
            boolean changed = false;
            for (List<Member> tuple : tupleList) {
                List<List<Member>> expanded =
                    Collections.singletonList(tuple);
                for (int i = 0; i < arity; i++) {
                    if (details[i] == null) {
                        continue;
                    }
                    final Member member = tuple.get(i);
                    List<Member> members = visible.get(member);
                    if (members == null) {
                        members =
                            RolapHierarchy.visibleMembers(
                                evaluator, details[i], member);
                        visible.put(member, members);
                    }
                    if (members.size() == 1 && members.get(0) == member) {
                        continue;
                    }
                    changed = true;
                    final List<List<Member>> next =
                        new ArrayList<List<Member>>();
                    for (List<Member> t : expanded) {
                        for (Member m : members) {
                            final List<Member> copy = new ArrayList<Member>(t);
                            copy.set(i, m);
                            next.add(copy);
                        }
                    }
                    expanded = next;
                }
                for (List<Member> t : expanded) {
                    result.add(t);
                }
            }
            return changed ? result : tupleList;
        }

        public static TupleList optimizeTupleList(
            Evaluator evaluator, TupleList tupleList, boolean checkSize)
        {
            if (!canOptimize(evaluator, tupleList)) {
                return tupleList;
            }

            // FIXME: We remove overlapping tuple entries only to pass
            // AggregationOnDistinctCountMeasuresTest
            // .testOptimizeListWithTuplesOfLength3 on Access. Without
            // the optimization, we generate a statement 7000
            // characters long and Access gives "Query is too complex".
            // The optimization is expensive, so we only want to do it
            // if the DBMS can't execute the query otherwise.
            if (false) {
                tupleList = removeOverlappingTupleEntries(tupleList);
            }
            tupleList =
                optimizeChildren(
                    tupleList,
                    evaluator.getSchemaReader(),
                    evaluator.getMeasureCube(),
                    evaluator);
            if (checkSize) {
                checkIfAggregationSizeIsTooLarge(tupleList);
            }
            return tupleList;
        }

        /**
         * In case of distinct count aggregation if a tuple which is a super
         * set of other tuples in the set exists then the child tuples can be
         * ignored.
         *
         * <p>For example. A list consisting of:
         *  (Gender.[All Gender], [Product].[All Products]),
         *  (Gender.[F], [Product].[Drink]),
         *  (Gender.[M], [Product].[Food])
         * Can be optimized to:
         *  (Gender.[All Gender], [Product].[All Products])
         *
         * @param list List of tuples
         */
        public static TupleList removeOverlappingTupleEntries(
            TupleList list)
        {
            TupleList trimmedList = list.cloneList(list.size());
            Member[] tuple1 = new Member[list.getArity()];
            Member[] tuple2 = new Member[list.getArity()];
            final TupleCursor cursor1 = list.tupleCursor();
            while (cursor1.forward()) {
                cursor1.currentToArray(tuple1, 0);
                if (trimmedList.isEmpty()) {
                    trimmedList.addTuple(tuple1);
                } else {
                    boolean ignore = false;
                    final TupleIterator iterator = trimmedList.tupleIterator();
                    while (iterator.forward()) {
                        iterator.currentToArray(tuple2, 0);
                        if (isSuperSet(tuple1, tuple2)) {
                            iterator.remove();
                        } else if (isSuperSet(tuple2, tuple1)
                            || isEqual(tuple1, tuple2))
                        {
                            ignore = true;
                            break;
                        }
                    }
                    if (!ignore) {
                        trimmedList.addTuple(tuple1);
                    }
                }
            }
            return trimmedList;
        }

        /**
         * Returns whether tuple1 is a superset of tuple2.
         *
         * @param tuple1 First tuple
         * @param tuple2 Second tuple
         * @return boolean Whether tuple1 is a superset of tuple2
         */
        public static boolean isSuperSet(Member[] tuple1, Member[] tuple2) {
            int parentLevelCount = 0;
            for (int i = 0; i < tuple1.length; i++) {
                Member member1 = tuple1[i];
                Member member2 = tuple2[i];

                if (!member2.isChildOrEqualTo(member1)) {
                    return false;
                }
                if (member1.getLevel().getDepth()
                    < member2.getLevel().getDepth())
                {
                    parentLevelCount++;
                }
            }
            return parentLevelCount > 0;
        }

        private static void checkIfAggregationSizeIsTooLarge(List list) {
            final IntegerProperty property =
                MondrianProperties.instance().MaxConstraints;
            final int maxConstraints = property.get();
            if (list.size() > maxConstraints) {
                throw newEvalException(
                    null,
                    "Aggregation is not supported over a list"
                    + " with more than " + maxConstraints + " predicates"
                    + " (see property " + property.getPath() + ")");
            }
        }

        public boolean dependsOn(Hierarchy hierarchy) {
            if (hierarchy.getDimension().isMeasures()) {
                return true;
            }
            return anyDependsButFirst(getCalcs(), hierarchy);
        }

        /**
         * In distinct Count aggregation, if tuple list is a result
         * m.children * n.children then it can be optimized to m * n
         *
         * <p>
         * E.g.
         * List consist of:
         *  (Gender.[F], [Store].[USA]),
         *  (Gender.[F], [Store].[USA].[OR]),
         *  (Gender.[F], [Store].[USA].[CA]),
         *  (Gender.[F], [Store].[USA].[WA]),
         *  (Gender.[F], [Store].[CANADA])
         *  (Gender.[M], [Store].[USA]),
         *  (Gender.[M], [Store].[USA].[OR]),
         *  (Gender.[M], [Store].[USA].[CA]),
         *  (Gender.[M], [Store].[USA].[WA]),
         *  (Gender.[M], [Store].[CANADA])
         * Can be optimized to:
         *  (Gender.[All Gender], [Store].[USA])
         *  (Gender.[All Gender], [Store].[CANADA])
         *
         *
         * @param tuples Tuples
         * @param reader Schema reader
         * @param baseCubeForMeasure Cube
         * @return xxxx
         */
        public static TupleList optimizeChildren(
            TupleList tuples,
            SchemaReader reader,
            Cube baseCubeForMeasure,
            Evaluator evaluator)
        {
            Map<Member, Integer>[] membersOccurencesInTuple =
                membersVersusOccurencesInTuple(tuples);
            int tupleLength = tuples.getArity();

            //noinspection unchecked
            Set<Member>[] sets = new Set[tupleLength];
            boolean optimized = false;
            for (int i = 0; i < tupleLength; i++) {
                if (areOccurencesEqual(membersOccurencesInTuple[i].values())) {
                    Set<Member> members = membersOccurencesInTuple[i].keySet();
                    int originalSize = members.size();
                    sets[i] =
                        optimizeMemberSet(
                            new LinkedHashSet<Member>(members),
                            reader,
                            baseCubeForMeasure,
                            evaluator);
                    if (sets[i].size() != originalSize) {
                        optimized = true;
                    }
                } else {
                    sets[i] =
                        new LinkedHashSet<Member>(
                            membersOccurencesInTuple[i].keySet());
                }
            }
            if (optimized && isCrossProduct(tuples, membersOccurencesInTuple)) {
                return crossProd(sets);
            }
            return tuples;
        }

        /**
         * Whether the tuples are every combination of their members. Only
         * then may each column be replaced by itself: {(F, S), (M, M)} has all
         * genders and all marital statuses, each once, and was turned into
         * (All, All) -- the grand total, silently -- until engine .131.
         */
        private static boolean isCrossProduct(
            TupleList tuples,
            Map<Member, Integer>[] membersOccurencesInTuple)
        {
            if (tuples.getArity() == 1) {
                return true;
            }
            long combinations = 1;
            for (Map<Member, Integer> members : membersOccurencesInTuple) {
                combinations *= members.size();
                if (combinations > tuples.size()) {
                    return false;
                }
            }
            // As many tuples as combinations, or more: all of them are there
            // unless some tuple is there twice.
            final Set<List<Member>> distinct = new HashSet<List<Member>>();
            for (List<Member> tuple : tuples) {
                distinct.add(new ArrayList<Member>(tuple));
            }
            return distinct.size() == combinations;
        }

        /**
         * Finds member occurrences in tuple and generates a map of Members
         * versus their occurrences in tuples.
         *
         * @param tupleList List of tuples
         * @return Map of the number of occurrences of each member in a tuple
         */
        public static Map<Member, Integer>[] membersVersusOccurencesInTuple(
            TupleList tupleList)
        {
            int tupleLength = tupleList.getArity();
            //noinspection unchecked
            Map<Member, Integer>[] counters = new Map[tupleLength];
            for (int i = 0; i < counters.length; i++) {
                counters[i] = new LinkedHashMap<Member, Integer>();
            }
            for (List<Member> tuple : tupleList) {
                for (int i = 0; i < tuple.size(); i++) {
                    Member member = tuple.get(i);
                    Map<Member, Integer> map = counters[i];
                    if (map.containsKey(member)) {
                        Integer count = map.get(member);
                        map.put(member, ++count);
                    } else {
                        map.put(member, 1);
                    }
                }
            }
            return counters;
        }

        private static Set<Member> optimizeMemberSet(
            Set<Member> members,
            SchemaReader reader,
            Cube baseCubeForMeasure,
            Evaluator evaluator)
        {
            boolean didOptimize;
            Set<Member> membersToBeOptimized = new LinkedHashSet<Member>();
            Set<Member> optimizedMembers = new LinkedHashSet<Member>();
            while (members.size() > 0) {
                Iterator<Member> iterator = members.iterator();
                Member first = iterator.next();
                if (first.isAll()) {
                    optimizedMembers.clear();
                    optimizedMembers.add(first);
                    return optimizedMembers;
                }
                membersToBeOptimized.add(first);
                iterator.remove();

                Member firstParentMember = first.getParentMember();
                while (iterator.hasNext()) {
                    Member current =  iterator.next();
                    if (current.isAll()) {
                        optimizedMembers.clear();
                        optimizedMembers.add(current);
                        return optimizedMembers;
                    }

                    Member currentParentMember = current.getParentMember();
                    if (firstParentMember == null
                        && currentParentMember == null
                        || (firstParentMember != null
                        && firstParentMember.equals(currentParentMember)))
                    {
                        membersToBeOptimized.add(current);
                        iterator.remove();
                    }
                }

                int childCountOfParent = -1;
                if (firstParentMember != null) {
                    childCountOfParent =
                        getChildCount(firstParentMember, reader, evaluator);
                }
                if (childCountOfParent != -1
                    && membersToBeOptimized.size() == childCountOfParent
                    && canOptimize(firstParentMember, baseCubeForMeasure))
                {
                    optimizedMembers.add(firstParentMember);
                    didOptimize = true;
                } else {
                    optimizedMembers.addAll(membersToBeOptimized);
                    didOptimize = false;
                }
                membersToBeOptimized.clear();

                if (members.size() == 0 && didOptimize) {
                    Set temp = members;
                    members = optimizedMembers;
                    optimizedMembers = temp;
                }
            }
            return optimizedMembers;
        }

        /**
         * Returns whether tuples are equal. They must have the same length.
         *
         * @param tuple1 First tuple
         * @param tuple2 Second tuple
         * @return whether tuples are equal
         */
        private static boolean isEqual(Member[] tuple1, Member[] tuple2) {
            for (int i = 0; i < tuple1.length; i++) {
                if (!tuple1[i].getUniqueName().equals(
                        tuple2[i].getUniqueName()))
                {
                    return false;
                }
            }
            return true;
        }

        private static boolean canOptimize(
            Member parentMember,
            Cube baseCube)
        {
            if (parentMember.getDataMember() != null) {
                // A parent-child member has rows of its own (its data
                // member) besides its children's, so all its children
                // together are less than the member: {children of Sheri
                // Nowmer} is 615 employees, Sheri Nowmer 616.
                return false;
            }
            return dimensionJoinsToBaseCube(
                parentMember.getDimension(), baseCube)
                || !parentMember.isAll();
        }

        private static TupleList crossProd(Set<Member>[] sets) {
            final List<TupleList> tupleLists = new ArrayList<TupleList>();
            for (Set<Member> set : sets) {
                tupleLists.add(
                    new UnaryTupleList(
                        new ArrayList<Member>(set)));
            }
            if (tupleLists.size() == 1) {
                return tupleLists.get(0);
            }
            return CrossJoinFunDef.mutableCrossJoin(tupleLists);
        }

        private static boolean dimensionJoinsToBaseCube(
            Dimension dimension,
            Cube baseCube)
        {
            HashSet<Dimension> dimensions = new HashSet<Dimension>();
            dimensions.add(dimension);
            return baseCube.nonJoiningDimensions(dimensions).size() == 0;
        }

        private static int getChildCount(
            Member parentMember,
            SchemaReader reader,
            Evaluator evaluator)
        {
            int childrenCountFromCache =
                reader.getChildrenCountFromCache(parentMember);
            if (childrenCountFromCache != -1) {
                return childrenCountFromCache;
            }
            return reader.getMemberChildren(parentMember).size();
        }
    }
}

// End AggregateFunDef.java
