/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2005-2005 Julian Hyde
// Copyright (C) 2005-2018 Hitachi Vantara
// Copyright (C) 2021 Sergei Semenkov
// All Rights Reserved.
*/
package mondrian.rolap.agg;

import mondrian.olap.*;
import mondrian.rolap.*;
import mondrian.rolap.RolapStar.Column;
import mondrian.rolap.RolapStar.Measure;
import mondrian.rolap.sql.SqlQuery;
import mondrian.spi.Dialect;
import mondrian.util.Pair;

import java.util.*;

/**
 * Provides the information necessary to generate SQL for a drill-through
 * request.
 *
 * @author jhyde
 * @author Richard M. Emberson
 */
class DrillThroughQuerySpec extends AbstractQuerySpec {
    private final DrillThroughCellRequest request;
    private final List<StarPredicate> listOfStarPredicates;
    private final List<String> columnNames;
    private final int maxColumnNameLength;
    private final List<OlapElement> fields;

    /** The columns {@link #sortLimited} sorts by, in order. */
    private final List<String> sortAliases = new ArrayList<String>();

    public DrillThroughQuerySpec(
        DrillThroughCellRequest request,
        StarPredicate starPredicateSlicer,
        List<OlapElement> fields, boolean countOnly)
    {
        super(request.getMeasure().getStar(), countOnly);
        this.request = request;
        if (starPredicateSlicer != null) {
            this.listOfStarPredicates =
                Collections.singletonList(starPredicateSlicer);
        } else {
            this.listOfStarPredicates = Collections.emptyList();
        }
        int tmpMaxColumnNameLength =
            getStar().getSqlQueryDialect().getMaxColumnNameLength();
        if (tmpMaxColumnNameLength == 0) {
            // From java.sql.DatabaseMetaData: "a result of zero means that
            // there is no limit or the limit is not known"
            maxColumnNameLength = Integer.MAX_VALUE;
        } else {
            maxColumnNameLength = tmpMaxColumnNameLength;
        }
        this.columnNames = computeDistinctColumnNames();
        this.fields = fields;
    }

    private List<String> computeDistinctColumnNames() {
        final List<String> columnNames = new ArrayList<String>();
        final Set<String> columnNameSet = new HashSet<String>();

        final RolapStar.Column[] columns = getColumns();
        for (RolapStar.Column column : columns) {
            addColumnName(column, columnNames, columnNameSet);
        }

        addColumnName(request.getMeasure(), columnNames, columnNameSet);

        return columnNames;
    }

    private void addColumnName(
        final RolapStar.Column column,
        final List<String> columnNames,
        final Set<String> columnNameSet)
    {
        String columnName = makeAlias(column, columnNames, columnNameSet);
        columnNames.add(columnName);
    }

    private String makeAlias(
        final RolapStar.Column column,
        final List<String> columnNames,
        final Set<String> columnNameSet)
    {
        String columnName = column.getName();
        if (columnName != null) {
            // nothing
        } else if (column.getExpression() instanceof MondrianDef.Column) {
            columnName = ((MondrianDef.Column) column.getExpression()).name;
        } else {
            columnName = "c" + Integer.toString(columnNames.size());
        }
        // Register the column name, and if it's not unique, append numeric
        // suffixes until it is. Also make sure that it is within the
        // range allowed by this SQL dialect.
        String originalColumnName = columnName;
        if (columnName.length() > maxColumnNameLength) {
            columnName = columnName.substring(0, maxColumnNameLength);
        }
        for (int j = 0; !columnNameSet.add(columnName); j++) {
            final String suffix = "_" + Integer.toString(j);
            columnName = originalColumnName;
            if (originalColumnName.length() + suffix.length()
                > maxColumnNameLength)
            {
                columnName =
                    originalColumnName.substring(
                        0, maxColumnNameLength - suffix.length());
            }
            columnName += suffix;
        }

        return columnName;
    }

    @Override
    protected boolean isPartOfSelect(RolapStar.Column col) {
        return request.includeInSelect(col);
    }

    @Override
    protected boolean isPartOfSelect(RolapStar.Measure measure) {
        return request.includeInSelect(measure);
    }

    public int getMeasureCount() {
        return request.getDrillThroughMeasures().size() > 0
            ? request.getDrillThroughMeasures().size()
            : 1;
    }

    public RolapStar.Measure getMeasure(final int i) {
        return request.getDrillThroughMeasures().size() > 0
            ? request.getDrillThroughMeasures().get(i)
            : request.getMeasure();
    }

    private boolean isSelectAliasTaken(Column[] cols, String alias) {
        if (columnNames.contains(alias)) {
            // Possible conflict of alias.
            for (int j = 0; j < cols.length; j++) {
                if (getColumnAlias(j).equals(alias)
                    && isPartOfSelect(cols[j]))
                {
                    // Definite conflict.
                    return true;
                }
            }
        }
        return false;
    }

    public String getMeasureAlias(final int i) {
        String alias =
            request.getDrillThroughMeasures().size() > 0
                ? request.getDrillThroughMeasures().get(i).getName()
                : columnNames.get(columnNames.size() - 1);
        int j = 0;
        String maybe = alias;
        final Column[] cols = getColumns();
        while (isSelectAliasTaken(cols, maybe)) {
            maybe = alias.concat("_").concat("" + j);
            j++;
        }
        return maybe;
    }

    public RolapStar.Column[] getColumns() {
        return request.getConstrainedColumns();
    }

    public String getColumnAlias(final int i) {
        return columnNames.get(i);
    }

    public StarColumnPredicate getColumnPredicate(final int i) {
        final StarColumnPredicate constr = request.getValueAt(i);
        return (constr == null)
            ? LiteralStarPredicate.TRUE
            : constr;
    }

    public Pair<String, List<SqlStatement.Type>> generateSqlQuery() {
        SqlQuery sqlQuery = newSqlQuery();
        sortAliases.clear();
        nonDistinctGenerateSql(sqlQuery);
        appendInapplicableFields(sqlQuery);
        if(this.request.getMaxRowCount() > 0) {
            sqlQuery.addRowLimit(this.request.getMaxRowCount());
        }
        final Pair<String, List<SqlStatement.Type>> sqlAndTypes =
            sqlQuery.toSqlAndTypes();
        if (countOnly || !isLimitedInSql()) {
            return sqlAndTypes;
        }
        return Pair.of(
            sortLimited(sqlAndTypes.left, sqlQuery.getDialect()),
            sqlAndTypes.right);
    }

    /** Whether the statement itself stops at MAXROWS rows (a LIMIT clause). */
    private boolean isLimitedInSql() {
        return request.getMaxRowCount() > 0
            && getStar().getSqlQueryDialect()
                .requiresDrillthroughMaxRowsInLimit();
    }

    /**
     * Sorts the rows the limited query found. The sort was in the query itself,
     * before its LIMIT: the database read and sorted every row of the cell, by
     * every column, to give the first 1000 (emondrian-community issue 4;
     * engine .138). Rows that all fit within MAXROWS come as before; of more
     * rows, which ones come is the database's choice.
     */
    private String sortLimited(String sql, Dialect dialect) {
        final StringBuilder buf = new StringBuilder("select * from (");
        buf.append(sql).append(") as ")
            .append(dialect.quoteIdentifier("drillthrough"));
        String separator = " order by ";
        for (String alias : sortAliases) {
            buf.append(separator).append(
                dialect.generateOrderItem(
                    dialect.quoteIdentifier(alias), false, true, true));
            separator = ", ";
        }
        return buf.toString();
    }

    @Override
    protected List<RolapStar.Column> getItems() {
        List<RolapStar.Column> items = super.getItems();
        List<RolapStar.Column> sortedItems = new ArrayList<RolapStar.Column>();
        for(RolapStar.Column item: this.request.getDrillThroughItems()) {
            if(items.contains(item)) {
                sortedItems.add(item);
                items.remove(item);
            }
        }
        for(RolapStar.Column item:items) {
            sortedItems.add(item);
        }
        return sortedItems;
    }

    /**
     * Adds each inapplicable member to the sqlQuery as a placeholder.
     * A drillthrough query can have inapplicable members included in the
     * RETURN clause in the case of virtual cubes.
     * We include these fields in the output because they've been
     * specifically requested, even though they have no associated
     * data.
     */
    private void appendInapplicableFields(SqlQuery sqlQuery) {
        for (OlapElement member : request.getNonApplicableMembers()) {
            sqlQuery.addSelect(
                "NULL", SqlStatement.Type.STRING, member.getName());
        }
    }

    protected void addMeasure(final int i, final SqlQuery sqlQuery) {
        RolapStar.Measure measure = getMeasure(i);

        if (!isPartOfSelect(measure)) {
            return;
        }

        Util.assertTrue(measure.getTable() == getStar().getFactTable());
        measure.getTable().addToFrom(sqlQuery, false, true);

        if (!countOnly) {
            String expr = measure.generateExprString(sqlQuery);
            sqlQuery.addSelect(expr, null, getMeasureAlias(i));
        }
    }

    protected boolean isAggregate() {
        return false;
    }

    protected boolean isOrdered() {
        return true;
    }

    protected void addOrderBy(SqlQuery sqlQuery, String expr, String alias) {
        if (isLimitedInSql()) {
            sortAliases.add(alias);
        } else {
            super.addOrderBy(sqlQuery, expr, alias);
        }
    }

    protected List<StarPredicate> getPredicateList() {
        return listOfStarPredicates;
    }

    protected void extraPredicates(SqlQuery sqlQuery) {
        super.extraPredicates(sqlQuery);

        if (countOnly) {
            return;
        }
        // generate the select list
        final Set<String> columnNameSet = new HashSet<String>();
        columnNameSet.addAll(columnNames);

        List<StarPredicate> predicateList = getPredicateList();
        for (StarPredicate predicate : predicateList) {
            for (RolapStar.Column column
                : predicate.getConstrainedColumnList())
            {
              // add to Select clause only columns
              // that are not yet in Select clause
              // there is no need to have the same column twice
                if (request.includeInSelect(column)
                    && !columnNameSet.contains(column.getName()))
                {
                    sqlQuery.addSelect(
                        column.generateExprString(sqlQuery),
                        column.getInternalType(),
                        makeAlias(column, columnNames, columnNameSet));
                }
            }
        }
    }
}

// End DrillThroughQuerySpec.java
