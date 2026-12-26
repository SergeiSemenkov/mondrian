/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Sergei Semenkov
// All rights reserved.
*/
package mondrian.olap.fun;

import mondrian.calc.Calc;
import mondrian.calc.TupleList;
import mondrian.olap.*;
import mondrian.olap.fun.sort.Sorter;
import mondrian.rolap.RolapUtil;

import java.util.*;

/**
 * The rows that share the last place of a limited set: DAX's TOPN returns all
 * of them, MDX's TopCount and Head only as many as asked for. Blank values are
 * no tie: a limit among the rows without a value stays the limit.
 */
class Ties {
    private Ties() {
    }

    /** The values of the keys at a tuple. The evaluator is left as it was. */
    static Object[] values(Evaluator evaluator, List<Member> tuple, Calc[] keys) {
        final int savepoint = evaluator.savepoint();
        try {
            evaluator.setNonEmpty(false);
            evaluator.setContext(tuple);
            final Object[] values = new Object[keys.length];
            for (int i = 0; i < keys.length; i++) {
                values[i] = keys[i].evaluate(evaluator);
            }
            return values;
        } finally {
            evaluator.restore(savepoint);
        }
    }

    /** Whether two rows have the same place: equal keys, not all of them blank. */
    static boolean equal(Object[] a, Object[] b) {
        boolean blank = true;
        for (int i = 0; i < a.length; i++) {
            if (a[i] == RolapUtil.valueNotReadyException
                || b[i] == RolapUtil.valueNotReadyException
                || Sorter.compareValues(a[i], b[i]) != 0)
            {
                return false;
            }
            blank &= isBlank(a[i]);
        }
        return !blank;
    }

    static boolean isBlank(Object value) {
        // DoubleNull: a formula whose cells are not loaded yet returns it, not
        // "not ready", and every row was a tie in the loading pass.
        return value == null || value == Util.nullValue
            || value == RolapUtil.sqlNullValue
            || value instanceof Double
            && ((Double) value).doubleValue() == FunUtil.DoubleNull;
    }

    /**
     * How many tuples of a list sorted by the keys to keep: <code>count</code>,
     * and those after them with the keys of the last one.
     */
    static int count(Evaluator evaluator, TupleList sorted, int count, Calc[] keys) {
        if (count <= 0 || count >= sorted.size()) {
            return count;
        }
        final Object[] last = values(evaluator, sorted.get(count - 1), keys);
        int end = count;
        while (end < sorted.size()
            && equal(last, values(evaluator, sorted.get(end), keys)))
        {
            end++;
        }
        return end;
    }
}

// End Ties.java
