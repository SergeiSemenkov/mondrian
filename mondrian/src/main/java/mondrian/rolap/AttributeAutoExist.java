/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.rolap;

import mondrian.calc.TupleList;
import mondrian.olap.Evaluator;
import mondrian.olap.Member;
import mondrian.olap.fun.CrossJoinFunDef;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Auto-exist between two hierarchies of one dimension, as Analysis Services applies it: a member
 * of one exists with a member of the other when the dimension table has a row with both. In the
 * attribute model every attribute is a hierarchy of its own, so Exists, which relates members
 * only along one hierarchy, related none of them: a list of Store City under a Store State
 * filter listed every city.
 *
 * <p>The combinations are read once per schema and cube, until its caches are flushed (engine .141),
 * through {@link SqlTupleReader} with no fact table: the two levels' columns from the dimension's
 * own table, which is one table for two attributes of it. Two hierarchies over different tables
 * come back as their crossjoin, which relates every pair, as before.
 */
public class AttributeAutoExist {

    private final Map<String, Set<String>> combinations = new HashMap<>();

    /**
     * Whether {@code a} and {@code b} exist together. Members that this does not apply to (one
     * dimension's members of the same hierarchy, an All member, a calculated member, different
     * dimensions) are related as before, so the answer is true.
     */
    public boolean exist(Evaluator evaluator, Member a, Member b) {
        if (!applies(a, b)) {
            return true;
        }
        RolapLevel levelA = (RolapLevel) a.getLevel();
        RolapLevel levelB = (RolapLevel) b.getLevel();
        String key = levelA.getUniqueName() + "\u0000" + levelB.getUniqueName();
        Set<String> pairs = combinations.get(key);
        if (pairs == null) {
            pairs = read(evaluator, levelA, levelB);
            combinations.put(key, pairs);
        }
        return pairs.contains(a.getUniqueName() + "\u0000" + b.getUniqueName());
    }

    public static boolean applies(Member a, Member b) {
        return a instanceof RolapMember && b instanceof RolapMember
            && !a.isAll() && !b.isAll() && !a.isCalculated() && !b.isCalculated()
            && !a.isNull() && !b.isNull()
            && a.getHierarchy() != b.getHierarchy()
            && a.getDimension().equals(b.getDimension())
            && !a.getDimension().isMeasures()
            && a.getLevel() instanceof RolapLevel && b.getLevel() instanceof RolapLevel
            && !((RolapLevel) a.getLevel()).isParentChild()
            && !((RolapLevel) b.getLevel()).isParentChild();
    }

    private static Set<String> read(Evaluator evaluator, RolapLevel levelA, RolapLevel levelB) {
        Set<String> pairs = new HashSet<>();
        for (List<Member> tuple : read(evaluator, List.of(levelA, levelB))) {
            pairs.add(tuple.get(0).getUniqueName() + "\u0000" + tuple.get(1).getUniqueName());
        }
        return pairs;
    }

    /**
     * The combinations of the levels' members in the dimension's own table(s), kept with the
     * schema's native sets and flushed with them. Read without the connection's role, so they
     * serve every session of the schema: the callers only ask about members they were given.
     */
    private static TupleList read(Evaluator evaluator, List<RolapLevel> levels) {
        List<String> key = new ArrayList<>();
        // Two cubes can each have a dimension of one name over different tables.
        key.add(evaluator.getCube().getName());
        for (RolapLevel level : levels) {
            key.add(level.getUniqueName());
        }
        RolapNativeRegistry registry = ((RolapCube) evaluator.getCube()).getSchema().getNativeRegistry();
        TupleList tuples = registry.getCombinations(key);
        if (tuples == null) {
            SqlTupleReader reader = new SqlTupleReader(new DimensionTableConstraint(evaluator, key));
            for (RolapLevel level : levels) {
                reader.addLevelMembers(level, level.getHierarchy().getMemberReader().getMemberBuilder(), null);
            }
            tuples = reader.readTuples(evaluator.getSchemaReader().getDataSource(), null, null);
            if (!mondrian.olap.MondrianProperties.instance().DisableCaching.get()) {
                registry.putCombinations(key, tuples);
            }
        }
        return tuples;
    }

    /**
     * The crossjoin of {@code lists}, sets of attributes of one dimension, without the tuples its
     * table has no row for; in the crossjoin's order. A list of All members, a parent-child level or
     * calculated members has no column to test and is joined with every combination of the others.
     */
    public TupleList crossJoin(Evaluator evaluator, List<TupleList> lists) {
        int arity = 0;
        // Per column of the result: its list, the column in it, and its level when it is tested.
        List<Integer> tested = new ArrayList<>();
        List<RolapLevel> levels = new ArrayList<>();
        for (int i = 0; i < lists.size(); i++) {
            arity += lists.get(i).getArity();
            RolapLevel level = lists.get(i).getArity() == 1 ? levelOf(lists.get(i)) : null;
            if (level != null) {
                if (!levels.isEmpty() && !levels.get(0).getDimension().equals(level.getDimension())) {
                    throw mondrian.olap.Util.newError("AttributeCrossJoin takes sets of one dimension: "
                        + levels.get(0).getUniqueName() + ", " + level.getUniqueName());
                }
                tested.add(i);
                levels.add(level);
            }
        }
        if (tested.size() < 2) {
            return CrossJoinFunDef.mutableCrossJoin(lists);
        }
        List<Map<String, Integer>> positions = new ArrayList<>();
        for (int i : tested) {
            Map<String, Integer> position = new HashMap<>();
            for (int row = 0; row < lists.get(i).size(); row++) {
                position.putIfAbsent(identity(lists.get(i).get(0, row)), row);
            }
            positions.add(position);
        }
        // Each combination as the rows its members have in their lists; sorted, that is the
        // crossjoin's order. A member not in its list (a hidden one) drops the combination.
        java.util.TreeSet<int[]> rows = new java.util.TreeSet<>(java.util.Arrays::compare);
        combination:
        for (List<Member> tuple : read(evaluator, levels)) {
            int[] row = new int[levels.size()];
            for (int c = 0; c < row.length; c++) {
                Integer position = positions.get(c).get(identity(tuple.get(c)));
                if (position == null) {
                    continue combination;
                }
                row[c] = position;
            }
            rows.add(row);
        }
        List<List<Member>> result = new ArrayList<>();
        addTuples(lists, tested, new ArrayList<>(rows), 0, new ArrayList<>(), result);
        TupleList list = mondrian.calc.TupleCollections.createList(arity, result.size());
        list.addAll(result);
        return list;
    }

    /** Crosses the sorted rows of the tested lists with the others, keeping the lists' order. */
    private static void addTuples(
        List<TupleList> lists, List<Integer> tested, List<int[]> rows, int i,
        List<Member> prefix, List<List<Member>> result)
    {
        if (rows.isEmpty()) {
            return;
        }
        if (i == lists.size()) {
            result.add(new ArrayList<>(prefix));
            return;
        }
        int column = tested.indexOf(i);
        if (column < 0) {
            for (List<Member> tuple : lists.get(i)) {
                prefix.addAll(tuple);
                addTuples(lists, tested, rows, i + 1, prefix, result);
                prefix.subList(prefix.size() - tuple.size(), prefix.size()).clear();
            }
            return;
        }
        int from = 0;
        while (from < rows.size()) {
            int row = rows.get(from)[column];
            int to = from + 1;
            while (to < rows.size() && rows.get(to)[column] == row) {
                to++;
            }
            prefix.add(lists.get(i).get(0, row));
            addTuples(lists, tested, rows.subList(from, to), i + 1, prefix, result);
            prefix.remove(prefix.size() - 1);
            from = to;
        }
    }

    /** Two members can share a unique name (one caption, two keys); the key tells them apart. */
    private static String identity(Member member) {
        return member.getUniqueName() + "\u0000" + ((RolapMember) member).getKey();
    }

    /** The one level of the list's members when its columns can be tested, or null. */
    private static RolapLevel levelOf(TupleList list) {
        RolapLevel level = null;
        for (int row = 0; row < list.size(); row++) {
            Member member = list.get(0, row);
            if (!(member instanceof RolapMember) || !(member.getLevel() instanceof RolapLevel)
                || member.isAll() || member.isCalculated() || member.isNull()
                || ((RolapLevel) member.getLevel()).isParentChild()
                || (level != null && !level.equals(member.getLevel())))
            {
                return null;
            }
            level = (RolapLevel) member.getLevel();
        }
        return level;
    }

    /** No condition and no fact table: the levels' columns from their own table(s). */
    private static class DimensionTableConstraint extends DefaultTupleConstraint {
        private final Evaluator evaluator;
        private final List<Object> cacheKey;

        DimensionTableConstraint(Evaluator evaluator, List<String> key) {
            this.evaluator = evaluator;
            this.cacheKey = new ArrayList<>(key);
            cacheKey.add(AttributeAutoExist.class);
        }

        @Override
        public Evaluator getEvaluator() {
            return evaluator;
        }

        @Override
        public Object getCacheKey() {
            return cacheKey;
        }
    }
}

// End AttributeAutoExist.java
