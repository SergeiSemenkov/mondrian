/*
 * This software is subject to the terms of the Eclipse Public License v1.0
 * Agreement, available at the following URL:
 * http://www.eclipse.org/legal/epl-v10.html.
 * You must accept the terms of that agreement to use this software.
 */
package mondrian.calc.impl;

import mondrian.olap.Member;
import mondrian.olap.fun.TupleFilterDefinition;

import java.util.List;

/**
 * A tuple list that also knows how it was defined, so that an aggregation over it can be written
 * into SQL by its definition instead of by its tuples. Equal to any list of the same tuples.
 *
 * @see TupleFilterDefinition
 */
public class DefinedTupleList extends DelegatingTupleList {

    private final TupleFilterDefinition definition;

    public DefinedTupleList(int arity, List<List<Member>> list, TupleFilterDefinition definition) {
        super(arity, list);
        this.definition = definition;
    }

    public TupleFilterDefinition getDefinition() {
        return definition;
    }
}
