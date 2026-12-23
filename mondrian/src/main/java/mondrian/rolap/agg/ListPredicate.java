/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/

package mondrian.rolap.agg;

import mondrian.olap.Util;
import mondrian.rolap.*;
import mondrian.rolap.sql.SqlQuery;

import java.util.*;

/**
 * Base class for {@link AndPredicate} and {@link OrPredicate}.
 *
 * @see mondrian.rolap.agg.ListColumnPredicate
 *
 * @author jhyde
 */
public abstract class ListPredicate implements StarPredicate {
    protected final List<StarPredicate> children =
        new ArrayList<StarPredicate>();

    /**
     * Hash map of children predicates, keyed off of the hash code of each
     * child.  Each entry in the map is a list of predicates matching that
     * hash code.
     */
    private Map<Integer, List<StarPredicate>> childrenHashMap;

    /**
     * Pre-computed hash code for this list column predicate
     */
    private int hashValue;

    protected final List<RolapStar.Column> columns;

    private BitKey columnBitKey = null;

    protected ListPredicate(List<StarPredicate> predicateList) {
        childrenHashMap = null;
        hashValue = 0;
        // Ensure that columns are sorted by bit-key, for determinacy.
        final SortedSet<RolapStar.Column> columnSet =
            new TreeSet<RolapStar.Column>(RolapStar.Column.COMPARATOR);
        for (StarPredicate predicate : predicateList) {
            children.add(predicate);
            // A literal TRUE/FALSE constrains no column (its list holds null): engine .123,
            // a subselect whose set has no member the role sees is FALSE, ANDed here.
            for (RolapStar.Column column : predicate.getConstrainedColumnList()) {
                if (column != null) {
                    columnSet.add(column);
                }
            }
        }
        columns = new ArrayList<RolapStar.Column>(columnSet);
    }

    public List<RolapStar.Column> getConstrainedColumnList() {
        return columns;
    }

    public BitKey getConstrainedColumnBitKey() {
        if (columnBitKey == null) {
            for (StarPredicate predicate : children) {
                if (columnBitKey == null) {
                    columnBitKey =
                        predicate.getConstrainedColumnBitKey().copy();
                } else {
                    columnBitKey =
                        columnBitKey.or(predicate.getConstrainedColumnBitKey());
                }
            }
        }
        return columnBitKey;
    }

    public List<StarPredicate> getChildren() {
        return children;
    }

    public int hashCode() {
        // Don't use the default list hashcode because we want a hash code
        // that's not order dependent
        if (hashValue == 0) {
            hashValue = 37;
            for (StarPredicate child : children) {
                int childHashCode = child.hashCode();
                if (childHashCode != 0) {
                    hashValue *= childHashCode;
                }
            }
            hashValue ^= children.size();
        }
        return hashValue;
    }

    /**
     * Whether the two lists hold the same predicates, in any order. Checked both ways: with the
     * sizes and one direction only, {F, F} passed for {F, M}, and a distinct count over a set
     * with a repeated member was answered from the other set's aggregation, or never found its
     * own ("Query required more than ... iterations"), until engine .131.
     */
    public boolean equalConstraint(StarPredicate that) {
        if (!(that instanceof ListPredicate)
            || !getConstrainedColumnBitKey().equals(
                that.getConstrainedColumnBitKey()))
        {
            return false;
        }
        final ListPredicate thatPred = (ListPredicate) that;
        if (getChildren().size() != thatPred.getChildren().size()
            || !getOp().equals(thatPred.getOp()))
        {
            return false;
        }
        return containsAll(thatPred) && thatPred.containsAll(this);
    }

    /** Whether each of that list's predicates has an equal one in this list. */
    private boolean containsAll(ListPredicate that) {
        // Create a hash map of the children predicates, if not already done
        Map<Integer, List<StarPredicate>> map = childrenHashMap;
        if (map == null) {
            map = new HashMap<Integer, List<StarPredicate>>();
            for (StarPredicate child : getChildren()) {
                map.computeIfAbsent(
                    child.hashCode(), k -> new ArrayList<StarPredicate>()).add(child);
            }
            childrenHashMap = map;
        }
        for (StarPredicate thatChild : that.getChildren()) {
            boolean foundMatch = false;
            for (StarPredicate child
                : map.getOrDefault(
                    thatChild.hashCode(), Collections.<StarPredicate>emptyList()))
            {
                if (thatChild.equalConstraint(child)) {
                    foundMatch = true;
                    break;
                }
            }
            if (!foundMatch) {
                return false;
            }
        }
        return true;
    }

    public StarPredicate minus(StarPredicate predicate) {
        throw Util.needToImplement(this);
    }

    public void toSql(SqlQuery sqlQuery, StringBuilder buf) {
        if (children.size() == 1) {
            children.get(0).toSql(sqlQuery, buf);
        } else {
            int k = 0;
            buf.append("(");
            for (StarPredicate child : children) {
                if (k++ > 0) {
                    buf.append(" ").append(getOp()).append(" ");
                }
                child.toSql(sqlQuery, buf);
            }
            buf.append(")");
        }
    }

    protected abstract String getOp();

    public void describe(StringBuilder buf) {
        buf.append(getOp()).append("(");
        int k = 0;
        for (StarPredicate child : children) {
            if (k++ > 0) {
                buf.append(", ");
            }
            buf.append(child);
        }
        buf.append(')');
    }


    /**
     * The text, built once. A subcube predicate's text is part of every cell
     * lookup's AggregationKey (CellRequest.getSubcubePredicateString), and a
     * query with nested subselects rebuilt it, children included, for every
     * cell a NonEmptyCrossJoin or a Filter looked at: 12 of 18 stack samples
     * of a 56 s query (Wechsler BI01 Kundendashboard, 2026-12-16). The
     * children never change after construction.
     */
    private String text;

    public String toString() {
        String t = text;
        if (t == null) {
            final StringBuilder buf = new StringBuilder();
            describe(buf);
            text = t = buf.toString();
        }
        return t;
    }
}

// End ListPredicate.java
