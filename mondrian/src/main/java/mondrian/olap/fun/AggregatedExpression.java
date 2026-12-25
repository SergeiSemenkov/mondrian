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

import mondrian.mdx.*;
import mondrian.olap.*;
import mondrian.olap.type.*;

import java.util.*;

/**
 * What the second argument of <code>Aggregate(set, expression)</code> reads,
 * calculated members included: whether a stored measure, and whether the
 * current member of one of the set's hierarchies, which only an evaluation
 * member by member can give it.
 */
class AggregatedExpression {
    /** Functions that put the members of their first argument into the context. */
    private static final Set<String> ITERATORS = new HashSet<String>(
        Arrays.asList(
            "FILTER", "GENERATE", "ORDER", "TOPCOUNT", "BOTTOMCOUNT",
            "TOPPERCENT", "BOTTOMPERCENT", "TOPSUM", "BOTTOMSUM", "SUM",
            "AGGREGATE", "AVG", "MIN", "MAX", "MEDIAN", "STDEV", "STDDEV",
            "STDEVP", "STDDEVP", "VAR", "VARIANCE", "VARP", "VARIANCEP",
            "PERCENTILE"));

    /** Functions that start from the current member when given fewer arguments. */
    private static final Map<String, Integer> PERIODS =
        new HashMap<String, Integer>();
    static {
        PERIODS.put("YTD", 1);
        PERIODS.put("QTD", 1);
        PERIODS.put("MTD", 1);
        PERIODS.put("WTD", 1);
        PERIODS.put("PERIODSTODATE", 2);
        PERIODS.put("LASTPERIODS", 2);
        PERIODS.put("OPENINGPERIOD", 2);
        PERIODS.put("CLOSINGPERIOD", 2);
        PERIODS.put("PARALLELPERIOD", 3);
    }

    boolean readsMeasure;
    boolean readsCurrentMember;
    private final Set<List<Object>> visited = new HashSet<List<Object>>();

    AggregatedExpression(Exp set, Exp expression) {
        final Set<Hierarchy> hierarchies = hierarchies(set);
        if (hierarchies == null) {
            readsCurrentMember = true;
            return;
        }
        visit(expression, hierarchies);
    }

    /** The hierarchies of a set; null if its type does not say. */
    static Set<Hierarchy> hierarchies(Exp set) {
        final Type type = set.getType();
        if (!(type instanceof SetType)) {
            return null;
        }
        final Type element = ((SetType) type).getElementType();
        final Type[] types = element instanceof TupleType
            ? ((TupleType) element).elementTypes : new Type[] {element};
        final Set<Hierarchy> hierarchies = new HashSet<Hierarchy>();
        for (Type t : types) {
            if (t.getHierarchy() == null) {
                return null;
            }
            hierarchies.add(t.getHierarchy());
        }
        return hierarchies;
    }

    private void visit(Exp exp, Set<Hierarchy> hierarchies) {
        if (exp instanceof MemberExpr) {
            final Member member = ((MemberExpr) exp).getMember();
            if (!member.isCalculated()) {
                readsMeasure |= member.isMeasure();
            } else if (member.getExpression() != null
                && visited.add(Arrays.<Object>asList(member, hierarchies))) {
                visit(member.getExpression(), hierarchies);
            }
            return;
        }
        if (!(exp instanceof ResolvedFunCall)) {
            return;
        }
        final ResolvedFunCall call = (ResolvedFunCall) exp;
        final String name = call.getFunName().toUpperCase(Locale.ROOT);
        final Exp[] args = call.getArgs();
        if (call.getFunDef() instanceof UdfResolver.UdfFunDef) {
            readsCurrentMember = true;
        }
        if (name.equals("CURRENTMEMBER") && args.length == 1) {
            final Hierarchy hierarchy = args[0].getType().getHierarchy();
            if (hierarchy == null || hierarchies.contains(hierarchy)) {
                readsCurrentMember = true;
            }
        }
        final Integer explicit = PERIODS.get(name);
        if (explicit != null && args.length < explicit) {
            for (Hierarchy hierarchy : hierarchies) {
                if (hierarchy.getDimension().getDimensionType()
                    == mondrian.olap.DimensionType.TimeDimension)
                {
                    readsCurrentMember = true;
                }
            }
        }
        Set<Hierarchy> inner = hierarchies;
        if (args.length > 1 && ITERATORS.contains(name)) {
            final Set<Hierarchy> bound = hierarchies(args[0]);
            if (bound != null) {
                inner = new HashSet<Hierarchy>(hierarchies);
                inner.removeAll(bound);
            }
        }
        for (int i = 0; i < args.length; i++) {
            visit(args[i], i == 0 ? hierarchies : inner);
        }
    }
}

// End AggregatedExpression.java
