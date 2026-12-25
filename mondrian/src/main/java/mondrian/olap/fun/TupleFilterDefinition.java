/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.olap.fun;

import mondrian.mdx.LevelExpr;
import mondrian.mdx.MemberExpr;
import mondrian.mdx.NamedSetExpr;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.Exp;
import mondrian.olap.Hierarchy;
import mondrian.olap.Level;
import mondrian.olap.Member;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The definition of a set of the form
 * {@code Filter(<level>.Members x ... x <level>.Members, NOT IsEmpty(<m1>) OR ... OR NOT IsEmpty(<mn>))},
 * where every {@code <m>} is a stored measure: the tuples of those levels that have a value of one
 * of those measures. Power BI Desktop filters every table's total row, and every table row filter,
 * with exactly this ({@code FILTER(SUMMARIZE(VALUES(table), columns...), NOT ISBLANK(m) || ...)}).
 *
 * <p>Aggregated over, such a set was written into SQL as one OR branch per tuple: a total over a
 * table of about 2,000 rows of six columns was a 514,640-character statement, which ClickHouse
 * refused ("Max query size exceeded", BI01 Care Management, 2026-12-10). Knowing the definition,
 * the SQL can say it instead -- {@code (columns) IN (SELECT columns ... GROUP BY columns HAVING
 * m IS NOT NULL ...)} -- whatever the number of tuples (see
 * {@code mondrian.rolap.agg.TupleSubqueryPredicate}).
 */
public final class TupleFilterDefinition {

    private final List<Level> levels;
    private final List<Member> measures;

    private TupleFilterDefinition(List<Level> levels, List<Member> measures) {
        this.levels = Collections.unmodifiableList(levels);
        this.measures = Collections.unmodifiableList(measures);
    }

    /** The levels, in the order of the tuples' members. */
    public List<Level> getLevels() {
        return levels;
    }

    /** The stored measures, one of which has a value for every tuple of the set. */
    public List<Member> getMeasures() {
        return measures;
    }

    /** The definition of {@code setExp}, or null if it is not of that form. */
    public static TupleFilterDefinition of(Exp setExp) {
        // The engine wraps a named set's use in Cache(...).
        for (int depth = 0; depth < 4; depth++) {
            if (setExp instanceof ResolvedFunCall
                && "Cache".equalsIgnoreCase(((ResolvedFunCall) setExp).getFunName())
                && ((ResolvedFunCall) setExp).getArgCount() == 1)
            {
                setExp = ((ResolvedFunCall) setExp).getArg(0);
            } else if (setExp instanceof NamedSetExpr) {
                setExp = ((NamedSetExpr) setExp).getNamedSet().getExp();
            } else {
                break;
            }
        }
        if (!(setExp instanceof ResolvedFunCall)) {
            return null;
        }
        ResolvedFunCall call = (ResolvedFunCall) setExp;
        if (!"Filter".equalsIgnoreCase(call.getFunName()) || call.getArgCount() != 2) {
            return null;
        }
        List<Level> levels = new ArrayList<Level>();
        if (!levelsOf(call.getArg(0), levels) || levels.isEmpty()) {
            return null;
        }
        Set<Hierarchy> hierarchies = new HashSet<Hierarchy>();
        for (Level level : levels) {
            if (level.isAll() || !hierarchies.add(level.getHierarchy())) {
                return null;
            }
        }
        List<Member> measures = new ArrayList<Member>();
        if (!notEmptyMeasures(call.getArg(1), measures) || measures.isEmpty()) {
            return null;
        }
        return new TupleFilterDefinition(levels, measures);
    }

    private static boolean levelsOf(Exp exp, List<Level> into) {
        if (!(exp instanceof ResolvedFunCall)) {
            return false;
        }
        ResolvedFunCall call = (ResolvedFunCall) exp;
        String name = call.getFunName();
        if ("CrossJoin".equalsIgnoreCase(name) || "NonEmptyCrossJoin".equalsIgnoreCase(name)
            || "AttributeCrossJoin".equalsIgnoreCase(name)
            || "*".equals(name))
        {
            for (Exp arg : call.getArgs()) {
                if (!levelsOf(arg, into)) {
                    return false;
                }
            }
            return true;
        }
        if (("AllMembers".equalsIgnoreCase(name) || "Members".equalsIgnoreCase(name))
            && call.getArgCount() == 1 && call.getArg(0) instanceof LevelExpr)
        {
            into.add(((LevelExpr) call.getArg(0)).getLevel());
            return true;
        }
        return false;
    }

    /** OR / () of NOT IsEmpty(stored measure), the measures collected. */
    private static boolean notEmptyMeasures(Exp exp, List<Member> into) {
        if (!(exp instanceof ResolvedFunCall)) {
            return false;
        }
        ResolvedFunCall call = (ResolvedFunCall) exp;
        String name = call.getFunName();
        if ("OR".equalsIgnoreCase(name) || "()".equals(name)) {
            for (Exp arg : call.getArgs()) {
                if (!notEmptyMeasures(arg, into)) {
                    return false;
                }
            }
            return true;
        }
        if (!"NOT".equalsIgnoreCase(name) || call.getArgCount() != 1
            || !(call.getArg(0) instanceof ResolvedFunCall))
        {
            return false;
        }
        ResolvedFunCall isEmpty = (ResolvedFunCall) call.getArg(0);
        if (!"IsEmpty".equalsIgnoreCase(isEmpty.getFunName()) || isEmpty.getArgCount() != 1) {
            return false;
        }
        Member measure = storedMeasure(isEmpty.getArg(0));
        if (measure == null) {
            return false;
        }
        into.add(measure);
        return true;
    }

    /** A stored measure, or a calculated one that is nothing but a stored measure. */
    private static Member storedMeasure(Exp exp) {
        for (int depth = 0; depth < 4 && exp instanceof MemberExpr; depth++) {
            Member member = ((MemberExpr) exp).getMember();
            if (!member.isMeasure()) {
                return null;
            }
            if (!member.isCalculated()) {
                return member;
            }
            exp = member.getExpression();
        }
        return null;
    }
}
