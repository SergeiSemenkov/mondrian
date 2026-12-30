/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/
package mondrian.olap.fun;

import mondrian.mdx.*;
import mondrian.olap.*;
import mondrian.olap.type.Type;
import mondrian.rolap.RolapSchema;

import java.util.*;

/**
 * Visitor which collects any non-measure base members encountered while
 * traversing an expression.
 *
 * <p>This Visitor is used by the native set classes as well as the crossjoin
 * optimizer (CrossjoinFunDef.nonEmptyList) to identify members within
 * an expression which may conflict with members used as a constraint.</p>
 *
 * <p>If the boolean mapToAllMember is true, then any occurrences of
 * a Dimension/Hierarchy/Level will result in the corresponding [All] member
 * being added to the collection.  Likewise if a specific member is
 * visited, the [All] member of it's corresponding hierarchy will be
 * added.</p>
 *
 * <p>The mapToAllMember behavior will be used for any subexpression under
 * one of the functions in the blacklist collection below.</p>
 */
public class MemberExtractingVisitor extends MdxVisitorImpl {

    private final Set<Member> memberSet;
    private final ResolvedFunCallFinder finder;
    private final Set<Member> activeMembers;
    private final ResolvedFunCall call;
    private final boolean mapToAllMember;

    /**
     * Whether what this walk collected depends on more than the expressions
     * walked: a parameter's value, or a calculated member skipped because it
     * was already being walked (a cycle). Shared with the visitors this one
     * starts, so such a result is not remembered.
     */
    private final boolean[] uncacheable;

    /**
     * This list of functions are "blacklisted" because
     * occurrence of a member/dim/level/hierarchy within
     * one of these expressions would result in a set of members
     * that cannot be determined from the expression itself.
     */
    private static final String[] unsafeFuncNames = new String[] {
        "Ytd", "Mtd", "Qtd", "Wtd", "BottomCount", "TopCount", "ClosingPeriod",
        "Cousin", "FirstChild", "FirstSibling", "LastChild", "LastPeriods",
        "LastSibling", "ParallelPeriod", "PeriodsToDate", "Parent",
        "PrevMember", "NextMember", "Ancestor", "Ancestors"
    };
    private static final List<String> blacklist = Collections.unmodifiableList(
        Arrays.asList(unsafeFuncNames));

    public MemberExtractingVisitor(
        Set<Member> memberSet, ResolvedFunCall call, boolean mapToAllMember)
    {
        this(memberSet, call, mapToAllMember, new HashSet<Member>(),
            new boolean[1]);
    }

    private MemberExtractingVisitor(
        Set<Member> memberSet, ResolvedFunCall call, boolean mapToAllMember,
        Set<Member> activeMembers, boolean[] uncacheable)
    {
        this.memberSet = memberSet;
        this.finder = new ResolvedFunCallFinder(call);
        this.call = call;
        this.mapToAllMember = mapToAllMember;
        this.activeMembers = activeMembers;
        this.uncacheable = uncacheable;
    }

    /**
     * Adds to {@code memberSet} the non-measure members {@code calculated}'s
     * expression names, its nested calculated members' included; the same as
     * walking that expression with {@code new MemberExtractingVisitor(memberSet,
     * null, false)}, remembered per expression.
     */
    public static void addMembersNamedBy(
        Member calculated, Set<Member> memberSet)
    {
        new MemberExtractingVisitor(memberSet, null, false)
            .visit(new MemberExpr(calculated));
    }

    public Object visit(ParameterExpr parameterExpr) {
        uncacheable[0] = true;
        final Parameter parameter = parameterExpr.getParameter();
        final Type type = parameter.getType();
        if (type instanceof mondrian.olap.type.MemberType) {
            final Object value = parameter.getValue();
            if (value instanceof Member) {
                final Member member = (Member) value;
                if (!member.isMeasure() && !member.isCalculated()) {
                    addMember(member);
                }
            } else {
               parameter.getDefaultExp().accept(this);
            }
        }
        return null;
    }

    public Object visit(MemberExpr memberExpr) {
        Member member = memberExpr.getMember();
        if (!member.isMeasure() && !member.isCalculated()) {
            addMember(member);
        } else if (member.isCalculated()) {
            if (call == null && !mapToAllMember) {
                // No call to look for (the finder could never find it), and
                // what the expression names does not depend on the walk
                addNestedMembers(member);
            } else if (activeMembers.add(member)) {
                Exp exp = member.getExpression();
                finder.found = false;
                exp.accept(finder);
                if (! finder.found) {
                    exp.accept(this);
                }
                activeMembers.remove(member);
            } else {
                uncacheable[0] = true;
            }
        }
        return null;
    }

    /**
     * Adds the members a calculated member's expression names, remembered with
     * the schema by that expression ({@link RolapSchema#getFormulaMembers}),
     * for walks with no call to stop at and no mapping to the All member. The
     * native crossjoin and context checks walked every calculated measure of
     * the query, every nested measure again each time it was named, for every
     * crossjoin of every cell: half the samples of a 19 s Power BI table query
     * (Wechsler BI01 Kundendashboard, 2026-12-17).
     */
    private void addNestedMembers(Member member) {
        final Exp exp = member.getExpression();
        if (exp == null) {
            return;
        }
        final Map<Exp, Set<Member>> remembered =
            ((RolapSchema) member.getDimension().getSchema())
                .getFormulaMembers();
        final Set<Member> known = remembered.get(exp);
        if (known != null) {
            memberSet.addAll(known);
            return;
        }
        if (!activeMembers.add(member)) {
            uncacheable[0] = true;
            return;
        }
        final Set<Member> named = new HashSet<Member>();
        final boolean[] ownUncacheable = new boolean[1];
        exp.accept(
            new MemberExtractingVisitor(
                named, null, false, activeMembers, ownUncacheable));
        activeMembers.remove(member);
        if (ownUncacheable[0]) {
            uncacheable[0] = true;
        } else {
            remembered.put(exp, Collections.unmodifiableSet(named));
        }
        memberSet.addAll(named);
    }

    public Object visit(DimensionExpr dimensionExpr) {
        // add the default hierarchy
        addToDimMemberSet(dimensionExpr.getDimension().getHierarchy());
        return null;
    }

    public Object visit(HierarchyExpr hierarchyExpr) {
        addToDimMemberSet(hierarchyExpr.getHierarchy());
        return null;
    }

    public Object visit(LevelExpr levelExpr) {
        addToDimMemberSet(levelExpr.getLevel().getHierarchy());
        return null;
    }

    public Object visit(ResolvedFunCall funCall) {
        if (funCall == call || onlyAsksAboutMembers(funCall)) {
            turnOffVisitChildren();
        } else if (blacklist.contains(funCall.getFunName())) {
            for (Exp arg : funCall.getArgs()) {
                arg.accept(
                    new MemberExtractingVisitor(
                        memberSet, call, true, new HashSet<Member>(),
                        uncacheable));
            }
            turnOffVisitChildren();
        }
        return null;
    }

    /**
     * Whether a call counts members, or reads the name or a property of one, and no cell: whatever members it goes
     * through, the cells of the measure around it stay where they are. DAX's HASONEVALUE is one,
     * Count({Ancestor(c.CurrentMember, level)}) = 1: taken for a measure that leaves the row, a crossjoin of months
     * and states kept those without facts (N89).
     */
    private static boolean onlyAsksAboutMembers(ResolvedFunCall funCall) {
        final String name = funCall.getFunName();
        return ("Count".equalsIgnoreCase(name) || "Name".equalsIgnoreCase(name) || "Caption".equalsIgnoreCase(name)
                || "UniqueName".equalsIgnoreCase(name) || "Properties".equalsIgnoreCase(name))
            && !readsCells(funCall.getArg(0));
    }

    private static boolean readsCells(Exp exp) {
        if (exp instanceof MemberExpr) {
            final Member member = ((MemberExpr) exp).getMember();
            return member.isMeasure() || member.isCalculated();
        }
        if (exp instanceof ResolvedFunCall) {
            for (Exp arg : ((ResolvedFunCall) exp).getArgs()) {
                if (readsCells(arg)) {
                    return true;
                }
            }
            return false;
        }
        // A named set or a parameter may read cells itself.
        return !(exp instanceof Literal || exp instanceof LevelExpr || exp instanceof HierarchyExpr
            || exp instanceof DimensionExpr);
    }

    private void addMember(Member member) {
        if (!mapToAllMember) {
            memberSet.add(member);
        } else {
            memberSet.add(member.getHierarchy().getAllMember());
        }
    }

    private void addToDimMemberSet(Hierarchy hierarchy) {
        if (mapToAllMember && !hierarchy.getDimension().isMeasures()) {
            memberSet.add(hierarchy.getAllMember());
        }
    }
}

// End MemberExtractingVisitor.java
