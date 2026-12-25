/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.olap.fun;

import mondrian.calc.*;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.rolap.AttributeAutoExist;

import java.util.ArrayList;
import java.util.List;

/**
 * <code>AttributeCrossJoin(&lt;Set1&gt;, &lt;Set2&gt;)</code>: the tuples of
 * the crossjoin that the dimension has a row for. Both sets are of attributes
 * of one dimension. Unlike NonEmptyCrossJoin it reads the dimension's own
 * table, so a combination without fact rows is there, as in a DAX SUMMARIZE of
 * the table; unlike Exists over the pairs it is right for any number of
 * attributes, when the calls are nested (each two may exist together where the
 * three do not). Non-standard, engine .141.
 */
public class AttributeCrossJoinFunDef extends CrossJoinFunDef {
    public static final String NAME = "AttributeCrossJoin";

    static final ReflectiveMultiResolver Resolver =
        new ReflectiveMultiResolver(
            NAME,
            "AttributeCrossJoin(<Set1>, <Set2>)",
            "Returns the combinations of two sets of attributes of one dimension that exist in the dimension table.",
            new String[]{"fxxx"},
            AttributeCrossJoinFunDef.class);

    public AttributeCrossJoinFunDef(FunDef dummyFunDef) {
        super(dummyFunDef);
    }

    public Calc compileCall(
        final ResolvedFunCall call, ExpCompiler compiler)
    {
        final List<ListCalc> operands = new ArrayList<ListCalc>();
        addOperands(call, compiler, operands);
        return new AbstractListCalc(
            call, operands.toArray(new Calc[operands.size()]))
        {
            // The combinations, read once per query.
            private final AttributeAutoExist autoExist =
                new AttributeAutoExist();

            public TupleList evaluateList(Evaluator evaluator) {
                final List<TupleList> lists = new ArrayList<TupleList>();
                for (ListCalc operand : operands) {
                    final TupleList list = operand.evaluateList(evaluator);
                    if (list.isEmpty()) {
                        return TupleCollections.emptyList(
                            getType().getArity());
                    }
                    lists.add(list);
                }
                return autoExist.crossJoin(evaluator, lists);
            }
        };
    }

    /** The operands of nested calls are read together, in one statement. */
    private static void addOperands(
        ResolvedFunCall call, ExpCompiler compiler, List<ListCalc> operands)
    {
        for (Exp arg : call.getArgs()) {
            if (arg instanceof ResolvedFunCall
                && ((ResolvedFunCall) arg).getFunDef()
                instanceof AttributeCrossJoinFunDef)
            {
                addOperands((ResolvedFunCall) arg, compiler, operands);
            } else {
                operands.add(compiler.compileList(arg));
            }
        }
    }
}

// End AttributeCrossJoinFunDef.java
