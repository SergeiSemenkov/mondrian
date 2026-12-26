/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2004-2005 TONBELLER AG
// Copyright (C) 2006-2017 Hitachi Vantara and others
// All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.mdx.MemberExpr;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.rolap.RestrictedMemberReader.MultiCardinalityDefaultMember;
import mondrian.rolap.RolapHierarchy.LimitedRollupMember;
import mondrian.rolap.aggmatcher.AggStar;
import mondrian.rolap.sql.*;

import java.util.*;

/**
 * limits the result of a Member SQL query to the current evaluation context.
 * All Members of the current context are joined against the fact table and only
 * those rows are returned, that have an entry in the fact table.
 *
 * <p>For example, if you have two dimensions, "invoice" and "time", and the
 * current context (e.g. the slicer) contains a day from the "time" dimension,
 * then only the invoices of that day are found. Used to optimize NON EMPTY.
 *
 * <p> The {@link TupleConstraint} methods may silently ignore calculated
 * members (depends on the <code>strict</code> c'tor argument), so these may
 * return more members than the current context restricts to. The
 * MemberChildren methods will never accept calculated members as parents,
 * these will cause an exception.
 *
 * @author av
 * @since Nov 2, 2005
 */
public class SqlContextConstraint
    implements MemberChildrenConstraint, TupleConstraint
{
    private final List<Object> cacheKey;
    private Evaluator evaluator;
    private boolean strict;

    /**
     * @param context evaluation context
     * @param strict false if more rows than requested may be returned
     * (i.e. the constraint is incomplete)
     *
     * @return false if this contstraint will not work for the current context
     */
    public static boolean isValidContext(Evaluator context, boolean strict) {
        return isValidContext(context, true, null, strict);
    }

    /**
     * @param context evaluation context
     * @param disallowVirtualCube if true, check for virtual cubes
     * @param levels levels being referenced in the current context
     * @param strict false if more rows than requested may be returned
     * (i.e. the constraint is incomplete)
     *
     * @return false if constraint will not work for current context
     */
    public static boolean isValidContext(
        Evaluator context,
        boolean disallowVirtualCube,
        Level [] levels,
        boolean strict)
    {
        if (context == null) {
            return false;
        }
        RolapCube cube = (RolapCube) context.getCube();
        if (disallowVirtualCube) {
            if (cube.isVirtual()) {
                return false;
            }
        }
        if (cube.isVirtual()) {
            Query query = context.getQuery();
            Set<RolapCube> baseCubes = new HashSet<RolapCube>();
            List<RolapCube> baseCubeList = new ArrayList<RolapCube>();
            if (!findVirtualCubeBaseCubes(query, baseCubes, baseCubeList)) {
                return false;
            }
            assert levels != null;
            query.setBaseCubes(baseCubeList);
        }

        if (SqlConstraintUtils.measuresConflictWithMembers(
                context.getQuery().getMeasuresMembers(), context.getMembers()))
        {
            // one or more dimension members referenced within measure calcs
            // conflict with the context members.  Not safe to apply
            // SqlContextConstraint.
            return false;
        }

        if (hasMultiMemberAggregate(context)) {
            return false;
        }

        // may return more rows than requested?
        if (!strict) {
            return true;
        }

        // we can not handle all calc members in slicer. Calc measure and some
        // like aggregates are exceptions
        Member[] members = context.getMembers();
        for (int i = 1; i < members.length; i++) {
            if (members[i].isCalculated()
                && !SqlConstraintUtils.isSupportedCalculatedMember(members[i]))
            {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the context holds a calculated Aggregate member (not the slicer's own) over more than
     * one member of a hierarchy. The SQL context constraint keeps one member per hierarchy
     * (SqlConstraintUtils.makeContextConstraintSet), so such a member was read as its first member
     * alone: a native NOT IsEmpty filter of cities under Aggregate({CA, WA, ...}) kept CA's cities
     * only, and a Power BI Top N ranked within a page filter on the states lost every city outside
     * the first state (T1.16-X2, 2026-11-24). The cells are right without native evaluation.
     */
    static boolean hasMultiMemberAggregate(Evaluator context) {
        Member[] members = context.getMembers();
        for (int i = 1; i < members.length; i++) {
            Member member = members[i];
            if (!member.isCalculated() || member.isMeasure()
                || member instanceof RolapResult.CompoundSlicerRolapMember
                || !SqlConstraintUtils.isSupportedCalculatedMember(member))
            {
                continue;
            }
            TupleConstraintStruct expanded = new TupleConstraintStruct();
            SqlConstraintUtils.expandSupportedCalculatedMember(
                member, context, expanded);
            if (!expanded.getDisjoinedTupleLists().isEmpty()) {
                return true;
            }
            Map<Hierarchy, Integer> perHierarchy = new HashMap<Hierarchy, Integer>();
            for (Member m : expanded.getMembers()) {
                Integer n = perHierarchy.get(m.getHierarchy());
                n = n == null ? 1 : n + 1;
                if (n > 1) {
                    return true;
                }
                perHierarchy.put(m.getHierarchy(), n);
            }
        }
        return false;
    }

    /** The base cubes a virtual cube's query reads, by its measures. */
    public static List<RolapCube> getVirtualCubeBaseCubes(Query query) {
        final List<RolapCube> baseCubeList = new ArrayList<RolapCube>();
        findVirtualCubeBaseCubes(query, new HashSet<RolapCube>(), baseCubeList);
        return baseCubeList;
    }

    /**
     * Locates base cubes related to the measures referenced in the query.
     *
     * @param query query referencing the virtual cube
     * @param baseCubes set of base cubes
     *
     * @return true if valid measures exist
     */
    private static boolean findVirtualCubeBaseCubes(
        Query query,
        Set<RolapCube> baseCubes,
        List<RolapCube> baseCubeList)
    {
        // Gather the unique set of level-to-column maps corresponding
        // to the underlying star/cube where the measure column
        // originates from.
        Set<Member> measureMembers = query.getMeasuresMembers();
        // if no measures are explicitly referenced, just use the default
        // measure
        if (measureMembers.isEmpty()) {
            Cube cube = query.getCube();
            Dimension dimension = cube.getDimensions()[0];
            query.addMeasuresMembers(
                dimension.getHierarchy().getDefaultMember());
        }
        for (Member member : query.getMeasuresMembers()) {
            if (member instanceof RolapStoredMeasure) {
                addMeasure(
                    (RolapStoredMeasure) member, baseCubes, baseCubeList);
            } else if (member instanceof RolapCalculatedMember) {
                addStoredMeasuresOf(
                    member, baseCubes, baseCubeList);
            }
        }
        if (baseCubes.isEmpty()) {
            return false;
        }
        return true;
    }

    /**
     * Adds information regarding a stored measure to maps
     *
     * @param measure the stored measure
     * @param baseCubes set of base cubes
     */
    private static void addMeasure(
        RolapStoredMeasure measure,
        Set<RolapCube> baseCubes,
        List<RolapCube> baseCubeList)
    {
        RolapCube baseCube = measure.getCube();
        if (baseCubes.add(baseCube)) {
            baseCubeList.add(baseCube);
        }
    }

    /**
     * The stored measures a calculated member's expression reaches, in the
     * order {@link #findMeasures} meets them, by expression (identity: an
     * expression has no equals of its own; weak keys, a query's formulas go
     * with it). isValidContext walked every calculated measure of a virtual
     * cube's query, nested ones included, for each non-empty level read of
     * each cell (Wechsler BI01 Kundendashboard, 2026-12-17). Remembered with
     * the schema ({@link RolapSchema#getFormulaStoredMeasures}).
     */
    private static void addStoredMeasuresOf(
        Member calculated,
        Set<RolapCube> baseCubes,
        List<RolapCube> baseCubeList)
    {
        final Exp exp = calculated.getExpression();
        if (exp == null) {
            return;
        }
        final Map<Exp, List<RolapStoredMeasure>> remembered =
            ((RolapSchema) calculated.getDimension().getSchema())
                .getFormulaStoredMeasures();
        List<RolapStoredMeasure> measures = remembered.get(exp);
        if (measures == null) {
            final List<RolapStoredMeasure> found =
                new ArrayList<RolapStoredMeasure>();
            collectStoredMeasures(exp, found, remembered);
            measures = Collections.unmodifiableList(found);
            remembered.put(exp, measures);
        }
        for (RolapStoredMeasure measure : measures) {
            addMeasure(measure, baseCubes, baseCubeList);
        }
    }

    /** {@link #findMeasures}'s walk, collecting the stored measures. */
    private static void collectStoredMeasures(
        Exp exp, List<RolapStoredMeasure> found,
        Map<Exp, List<RolapStoredMeasure>> remembered)
    {
        if (exp instanceof MemberExpr) {
            Member member = ((MemberExpr) exp).getMember();
            if (member instanceof RolapStoredMeasure) {
                found.add((RolapStoredMeasure) member);
            } else if (member instanceof RolapCalculatedMember) {
                Exp nested = member.getExpression();
                List<RolapStoredMeasure> known = remembered.get(nested);
                if (known != null) {
                    found.addAll(known);
                } else {
                    collectStoredMeasures(nested, found, remembered);
                }
            }
        } else if (exp instanceof ResolvedFunCall) {
            for (Exp arg : ((ResolvedFunCall) exp).getArgs()) {
                collectStoredMeasures(arg, found, remembered);
            }
        }
    }

    /**
     * Extracts the stored measures referenced in an expression
     *
     * @param exp expression
     * @param baseCubes set of base cubes
     */
    private static void findMeasures(
        Exp exp,
        Set<RolapCube> baseCubes,
        List<RolapCube> baseCubeList)
    {
        if (exp instanceof MemberExpr) {
            MemberExpr memberExpr = (MemberExpr) exp;
            Member member = memberExpr.getMember();
            if (member instanceof RolapStoredMeasure) {
                addMeasure(
                    (RolapStoredMeasure) member, baseCubes, baseCubeList);
            } else if (member instanceof RolapCalculatedMember) {
                addStoredMeasuresOf(
                    member, baseCubes, baseCubeList);
            }
        } else if (exp instanceof ResolvedFunCall) {
            ResolvedFunCall funCall = (ResolvedFunCall) exp;
            Exp [] args = funCall.getArgs();
            for (Exp arg : args) {
                findMeasures(arg, baseCubes, baseCubeList);
            }
        }
    }

    /**
    * Creates a SqlContextConstraint.
    *
    * @param evaluator Evaluator
    * @param strict defines the behaviour if the evaluator context
    * contains calculated members. If true, an exception is thrown,
    * otherwise calculated members are silently ignored. The
    * methods {@link mondrian.rolap.sql.MemberChildrenConstraint#addMemberConstraint(mondrian.rolap.sql.SqlQuery, mondrian.rolap.RolapCube, mondrian.rolap.aggmatcher.AggStar, RolapMember)} and
    * {@link mondrian.rolap.sql.MemberChildrenConstraint#addMemberConstraint(mondrian.rolap.sql.SqlQuery, mondrian.rolap.RolapCube, mondrian.rolap.aggmatcher.AggStar, java.util.List)} will
    * never accept a calculated member as parent.
    */
    SqlContextConstraint(RolapEvaluator evaluator, boolean strict) {
        this.evaluator = evaluator.push();
        this.strict = strict;
        cacheKey = new ArrayList<Object>();
        cacheKey.add(getClass());
        cacheKey.add(strict);

        List<Member> members = new ArrayList<Member>(Arrays.asList(evaluator.getMembers()));
        List<Member> expandedMembers = new ArrayList<Member>();

        // Now we'll need to expand the aggregated members
        expandedMembers.addAll(
            SqlConstraintUtils.expandSupportedCalculatedMembers(
                members,
                evaluator).getMembers());
        cacheKey.add(expandedMembers);
        // The slicer's tuples as far as the context is still at them. A member in their place is in the list
        // above: at F, at M and at All under a slicer of F and M are three different statements.
        cacheKey.add(evaluator.getOptimizedSlicerTuples(null));

        // Add restrictions imposed by Role based access filtering
        Map<Level, List<RolapMember>> roleMembers =
            SqlConstraintUtils.getRoleConstraintMembers(
                this.getEvaluator().getSchemaReader(),
                this.getEvaluator().getMembers());
        for (List<RolapMember> list : roleMembers.values()) {
            cacheKey.addAll(list);
        }

        // MONDRIAN-2597
        //For virtual cube we add all base cubes
        //associated with this virtual cube to the key
        if (evaluator.getCube().isVirtual()) {
            cacheKey.addAll(evaluator.getCube().getBaseCubes());
        }
    }

    /**
     * Called from MemberChildren: adds <code>parent</code> to the current
     * context and restricts the SQL resultset to that new context.
     */
    public void addMemberConstraint(
        SqlQuery sqlQuery,
        RolapCube baseCube,
        AggStar aggStar,
        RolapMember parent)
    {
        if (parent.isCalculated()) {
            throw Util.newInternal("cannot restrict SQL to calculated member");
        }
        final int savepoint = evaluator.savepoint();
        try {
            evaluator.setContext(parent);
            SqlConstraintUtils.addContextConstraint(
                sqlQuery, aggStar, evaluator, baseCube, strict);
        } finally {
            evaluator.restore(savepoint);
        }

         SqlConstraintUtils.addMemberConstraint(
                sqlQuery, baseCube, aggStar, parent, true);
    }

    /**
     * Adds <code>parents</code> to the current
     * context and restricts the SQL resultset to that new context.
     */
    public void addMemberConstraint(
        SqlQuery sqlQuery,
        RolapCube baseCube,
        AggStar aggStar,
        List<RolapMember> parents)
    {
        SqlConstraintUtils.addContextConstraint(
            sqlQuery, aggStar, evaluator, baseCube, strict);
        boolean exclude = false;
        SqlConstraintUtils.addMemberConstraint(
            sqlQuery, baseCube, aggStar, parents, true, false, exclude);
    }

    /**
     * Called from LevelMembers: restricts the SQL resultset to the current
     * context.
     */
    public void addConstraint(
        SqlQuery sqlQuery,
        RolapCube baseCube,
        AggStar aggStar)
    {
        SqlConstraintUtils.addContextConstraint(
            sqlQuery, aggStar, evaluator, baseCube, strict);
    }

    /**
     * Returns whether a join with the fact table is required. A join is
     * required if the context contains members from dimensions other than
     * level. If we are interested in the members of a level or a members
     * children then it does not make sense to join only one dimension (the one
     * that contains the requested members) with the fact table for NON EMPTY
     * optimization.
     */
    protected boolean isJoinRequired() {
        Member[] members = evaluator.getMembers();
        // members[0] is the Measure, so loop starts at 1
        for (int i = 1; i < members.length; i++) {
            if (!members[i].isAll()
                || members[i] instanceof LimitedRollupMember
                || members[i] instanceof MultiCardinalityDefaultMember)
            {
                return true;
            }
        }
        return false;
    }

    public void addLevelConstraint(
        SqlQuery sqlQuery,
        RolapCube baseCube,
        AggStar aggStar,
        RolapLevel level)
    {
        if (!isJoinRequired() && !factTableInFrom(sqlQuery, baseCube, aggStar, level)) {
            return;
        }
        if (aggStar == null && level instanceof RolapCubeLevel) {
            // The members are read from the fact table's own columns
            // (SqlTupleReader.factMappedLevels): nothing selects from the
            // level's table, so joining it would only cost the join.
            final RolapStar.Column column =
                ((RolapCubeLevel) level).getBaseStarKeyColumn(baseCube);
            if (column != null && column.getTable() != null) {
                final String alias = column.getTable().getAlias();
                if (sqlQuery.isReadFromFact(alias) && !sqlQuery.hasFromAlias(alias)) {
                    return;
                }
            }
        }
        SqlConstraintUtils.joinLevelTableToFactTable(
            sqlQuery, baseCube, aggStar, evaluator, (RolapCubeLevel)level);
    }

    /**
     * Whether the fact table is already in the FROM clause. The context alone
     * may not require the join while addMemberConstraint, which sets the parent
     * into the context, has added the fact table; a parent level with an
     * AttributeMapping is then constrained on the fact column, so nothing
     * joins the level's own table. Left unjoined, that table and the fact
     * table form a cartesian product: NON EMPTY Descendants([Time].[2003],
     * [Time].[Month]) on OnTime read the quarters of 2003 as every quarter in
     * the time view times every 2003 flight, in 3.3 s.
     */
    private static boolean factTableInFrom(
        SqlQuery sqlQuery,
        RolapCube baseCube,
        AggStar aggStar,
        RolapLevel level)
    {
        if (aggStar != null) {
            return false;
        }
        final RolapStar.Column column =
            ((RolapCubeLevel) level).getBaseStarKeyColumn(baseCube);
        return column != null
            && column.getStar().getFactTable() != null
            && sqlQuery.hasFromAlias(
                column.getStar().getFactTable().getAlias());
    }

    public MemberChildrenConstraint getMemberChildrenConstraint(
        RolapMember parent)
    {
        return this;
    }

    public Object getCacheKey() {
        return cacheKey;
    }

    public Evaluator getEvaluator() {
        return evaluator;
    }

    @Override
    public boolean supportsAggTables() {
        return true;
    }
}

// End SqlContextConstraint.java

