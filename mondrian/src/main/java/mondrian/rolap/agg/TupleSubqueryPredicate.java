/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.rolap.agg;

import mondrian.rolap.BitKey;
import mondrian.rolap.RolapAggregator;
import mondrian.rolap.RolapStar;
import mondrian.rolap.StarColumnPredicate;
import mondrian.rolap.StarPredicate;
import mondrian.rolap.sql.SqlQuery;
import mondrian.spi.Dialect;
import mondrian.util.Pair;

import java.util.Collections;
import java.util.List;

/**
 * A set of tuples written into SQL by its definition rather than tuple by tuple: the tuples of some
 * columns whose rows have a value of one of some measures,
 * {@code (c1, ..., cn) IN (SELECT c1, ..., cn FROM <fact> WHERE <context> GROUP BY c1, ..., cn
 * HAVING <agg>(m1) IS NOT NULL OR ...)}. See {@link mondrian.olap.fun.TupleFilterDefinition}.
 *
 * <p>Everything but the SQL is the enumerated predicate it wraps: what it constrains, how it
 * matches a cached cell ({@link #evaluate}), how it combines with others. So the engine's own
 * bookkeeping sees the same tuples as before; only the statement sent to the database changes.
 *
 * <p>A NULL never matches {@code IN}. A column in which some tuple is NULL is compared as
 * {@code (CASE WHEN c IS NULL THEN 1 ELSE 0 END, COALESCE(c, <default of its type>))} on both
 * sides; the other columns as themselves, which is exact: no tuple holds their NULL.
 *
 * <p>The subquery reads the same context as the statement it is in -- the other columns'
 * conditions -- because the set was evaluated in that context: a tuple belongs to it when the
 * measure has a value under those filters, not anywhere.
 */
public class TupleSubqueryPredicate implements StarPredicate {

    private final StarPredicate tuples;
    private final RolapStar star;
    private final List<RolapStar.Column> columns;
    private final boolean[] nullable;
    private final List<RolapStar.Measure> measures;

    public TupleSubqueryPredicate(
        StarPredicate tuples,
        RolapStar star,
        List<RolapStar.Column> columns,
        boolean[] nullable,
        List<RolapStar.Measure> measures)
    {
        this.tuples = tuples;
        this.star = star;
        this.columns = Collections.unmodifiableList(columns);
        this.nullable = nullable.clone();
        this.measures = Collections.unmodifiableList(measures);
    }

    /** The columns of the tuples. */
    public List<RolapStar.Column> getTupleColumns() {
        return columns;
    }

    public List<RolapStar.Column> getConstrainedColumnList() {
        return tuples.getConstrainedColumnList();
    }

    public BitKey getConstrainedColumnBitKey() {
        return tuples.getConstrainedColumnBitKey();
    }

    public void describe(StringBuilder buf) {
        tuples.describe(buf);
    }

    public boolean evaluate(List<Object> valueList) {
        return tuples.evaluate(valueList);
    }

    public boolean equalConstraint(StarPredicate that) {
        return that instanceof TupleSubqueryPredicate
            ? tuples.equalConstraint(((TupleSubqueryPredicate) that).tuples)
            : tuples.equalConstraint(that);
    }

    public StarPredicate minus(StarPredicate predicate) {
        return tuples.minus(predicate);
    }

    public StarPredicate or(StarPredicate predicate) {
        return tuples.or(predicate);
    }

    public StarPredicate and(StarPredicate predicate) {
        return tuples.and(predicate);
    }

    public int hashCode() {
        return tuples.hashCode();
    }

    public boolean equals(Object obj) {
        return obj instanceof TupleSubqueryPredicate
            && tuples.equals(((TupleSubqueryPredicate) obj).tuples);
    }

    public String toString() {
        return "TupleSubquery(" + tuples + ")";
    }

    public void toSql(SqlQuery sqlQuery, StringBuilder buf) {
        toSql(sqlQuery, buf,
            Collections.<Pair<RolapStar.Column, StarColumnPredicate>>emptyList());
    }

    /**
     * Writes the predicate, its subquery under the conditions {@code context} (columns other than
     * the tuples' own, and their predicates in the statement this one belongs to).
     */
    public void toSql(
        SqlQuery sqlQuery,
        StringBuilder buf,
        List<Pair<RolapStar.Column, StarColumnPredicate>> context)
    {
        final Dialect dialect = sqlQuery.getDialect();
        final SqlQuery inner = new SqlQuery(dialect);
        star.getFactTable().addToFrom(inner, false, false);

        StringBuilder outerKeys = new StringBuilder("(");
        for (int i = 0; i < columns.size(); i++) {
            RolapStar.Column column = columns.get(i);
            column.getTable().addToFrom(inner, false, true);
            String innerExpr = column.generateExprString(inner);
            String outerExpr = column.generateExprString(sqlQuery);
            inner.addGroupBy(innerExpr);
            for (String key : keys(innerExpr, column, i, dialect)) {
                inner.addSelect(key, null);
            }
            for (String key : keys(outerExpr, column, i, dialect)) {
                if (outerKeys.length() > 1) {
                    outerKeys.append(", ");
                }
                outerKeys.append(key);
            }
        }
        outerKeys.append(")");

        for (Pair<RolapStar.Column, StarColumnPredicate> condition : context) {
            RolapStar.Column column = condition.left;
            if (columns.contains(column) || column.getTable().isFunky()) {
                continue;
            }
            column.getTable().addToFrom(inner, false, true);
            String where = RolapStar.Column.createInExpr(
                column.generateExprString(inner), condition.right,
                column.getDatatype(), inner);
            if (!where.equals("true")) {
                inner.addWhere(where);
            }
        }

        StringBuilder having = new StringBuilder();
        for (RolapStar.Measure measure : measures) {
            measure.getTable().addToFrom(inner, false, true);
            RolapAggregator aggregator = measure.getAggregator();
            if (aggregator == RolapAggregator.Count
                || aggregator == RolapAggregator.DistinctCount)
            {
                // A count has a value in every group there is.
                having.setLength(0);
                break;
            }
            if (having.length() > 0) {
                having.append(" or ");
            }
            having.append(aggregator.getExpression(measure.generateExprString(inner)))
                .append(" is not null");
        }
        if (having.length() > 0) {
            inner.addHaving(having.toString());
        }

        buf.append(outerKeys).append(" in (").append(inner.toString()).append(")");
    }

    /** The comparable keys of one column: itself, or a NULL flag and its non-NULL value. */
    private String[] keys(String expr, RolapStar.Column column, int i, Dialect dialect) {
        if (!nullable[i]) {
            return new String[] {expr};
        }
        StringBuilder fallback = new StringBuilder();
        dialect.quote(fallback, defaultValue(column.getDatatype()), column.getDatatype());
        return new String[] {
            "CASE WHEN " + expr + " IS NULL THEN 1 ELSE 0 END",
            "COALESCE(" + expr + ", " + fallback + ")"
        };
    }

    private static Object defaultValue(Dialect.Datatype datatype) {
        switch (datatype) {
        case String:
            return "";
        case Date:
            return java.sql.Date.valueOf("1970-01-01");
        case Timestamp:
            return java.sql.Timestamp.valueOf("1970-01-01 00:00:00");
        case Time:
            return java.sql.Time.valueOf("00:00:00");
        case Boolean:
            return Boolean.FALSE;
        default:
            return 0;
        }
    }
}
