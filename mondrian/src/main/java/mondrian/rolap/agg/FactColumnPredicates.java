/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.rolap.agg;

import mondrian.rolap.RolapStar;
import mondrian.rolap.StarColumnPredicate;
import mondrian.rolap.StarPredicate;
import mondrian.rolap.sql.SqlQuery;

import java.util.ArrayList;
import java.util.List;

/**
 * Compound predicates (a subselect's, the shape every Power BI slicer and every
 * multi-member dashboard filter gives) rewritten onto the fact table's own
 * columns where the schema maps them ({@code AttributeMapping}, see
 * {@link RolapStar.Column#getFactColumnExpression()}), so that a query that
 * reads the fact table anyway does not join a dimension table only to test the
 * predicate. A cell load already reads a mapped column from the fact
 * ({@code AbstractQuerySpec.addColumn}); the subselect's predicate on the same
 * column joined the dimension back in.
 *
 * <p>Unlike {@link AggregatePredicates} a partial rewrite is fine: the fact
 * table is always there, so a column without a mapping, or a predicate type not
 * listed here (a member tuple, a tuple subquery), stays on its dimension table,
 * which joins as before. Only call this where the query reads the base fact
 * table, never an aggregate table.
 */
public final class FactColumnPredicates {

    private FactColumnPredicates() {
    }

    /** {@code predicate} with every mapped column read from the fact table. */
    public static StarPredicate onFact(StarPredicate predicate) {
        if (predicate instanceof AndPredicate || predicate instanceof OrPredicate) {
            List<StarPredicate> children = new ArrayList<StarPredicate>();
            boolean changed = false;
            for (StarPredicate child : ((ListPredicate) predicate).getChildren()) {
                StarPredicate rewritten = onFact(child);
                changed |= rewritten != child;
                children.add(rewritten);
            }
            if (!changed) {
                return predicate;
            }
            return predicate instanceof AndPredicate
                ? new AndPredicate(children)
                : new OrPredicate(children);
        }
        if (predicate instanceof NotPredicate) {
            StarPredicate inner = ((NotPredicate) predicate).getPredicate();
            StarPredicate rewritten = onFact(inner);
            return rewritten == inner ? predicate : new NotPredicate(rewritten);
        }
        // Value (and Member, its subclass) and List predicates over one column.
        if (predicate instanceof ValueColumnPredicate
            || predicate instanceof ListColumnPredicate)
        {
            StarColumnPredicate columnPredicate = (StarColumnPredicate) predicate;
            RolapStar.Column column = columnPredicate.getConstrainedColumn();
            if (column == null || column.getFactColumnExpression() == null
                || column.isFactNullMember()
                    && column.getFactForeignKey() == null)
            {
                return predicate;
            }
            for (RolapStar.Column constrained : predicate.getConstrainedColumnList()) {
                if (constrained.getBitPosition() != column.getBitPosition()) {
                    return predicate;
                }
            }
            return columnPredicate.cloneWithColumn(new FactColumn(column));
        }
        return predicate;
    }

    /**
     * Whether {@code column} is rendered on the fact table by this class, so
     * its own dimension table need not be added to the FROM.
     */
    public static boolean isOnFact(RolapStar.Column column) {
        return column instanceof FactColumn;
    }

    /** A star column rendered as the fact table's equal-valued column. */
    private static final class FactColumn extends RolapStar.Column {
        private final RolapStar.Column original;

        FactColumn(RolapStar.Column original) {
            super(original);
            this.original = original;
        }

        @Override
        public String generateExprString(SqlQuery query) {
            if (original.isFactNullMember()) {
                // A NULL copy is the #null member or a row with no dimension
                // row; the foreign key NOT NULL keeps the join's rows, so a
                // predicate on the copy, IS NULL included, stays exact.
                query.addWhereOnce(
                    original.getFactForeignKey().getExpression(query)
                        + " is not null");
            }
            return original.getFactColumnExpression().getExpression(query);
        }
    }
}

// End FactColumnPredicates.java
