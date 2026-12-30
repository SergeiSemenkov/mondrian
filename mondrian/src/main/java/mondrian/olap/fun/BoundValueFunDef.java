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

import mondrian.calc.*;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.calc.impl.GenericCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.olap.type.*;
import mondrian.rolap.RolapEvaluator;

import java.util.List;

/**
 * <code>BindValue("name", value, expression)</code> and <code>BoundValue("name", value)</code>: a value worked
 * out once, where BindValue stands, and read as it was wherever BoundValue stands beneath it, whatever members the
 * expression has moved to since. A variable of a DAX measure is one: in
 * <code>VAR a = [Sales] RETURN COUNTROWS(FILTER(ALL(c), [Sales] &gt; a)) + 1</code> it is the row's own sales.
 *
 * <p>The value may be a set too, a table variable; BoundValue is then that set.
 *
 * <p>System functions, written by the DAX module. BoundValue's second argument, the same value, only gives its
 * type; it is dropped when the call is resolved.
 */
class BoundValueFunDef extends FunDefBase {

    static final Resolver BIND = new BoundResolver("BindValue", 3);
    static final Resolver READ = new BoundResolver("BoundValue", 2);

    private final Type type;
    private final boolean bind;

    private BoundValueFunDef(String name, int category, Type type, int[] parameters, boolean bind) {
        super(name, name + "(<String>, ...)", "Reads a value as it was where it was bound", Syntax.Function,
            category, parameters);
        this.type = type;
        this.bind = bind;
    }

    @Override
    public Exp createCall(Validator validator, Exp[] args) {
        return new ResolvedFunCall(this, bind ? args : new Exp[] {args[0]}, type);
    }

    @Override
    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final String name = (String) ((Literal) call.getArg(0)).getValue();
        if (!bind && type instanceof SetType) {
            return new AbstractListCalc(call, new Calc[0], false) {
                @Override
                public TupleList evaluateList(Evaluator evaluator) {
                    return (TupleList) ((RolapEvaluator) evaluator).getBoundValue(name);
                }
            };
        }
        if (!bind) {
            return new GenericCalc(call, new Calc[0]) {
                @Override
                public Object evaluate(Evaluator evaluator) {
                    return ((RolapEvaluator) evaluator).getBoundValue(name);
                }
            };
        }
        final Calc value = call.getArg(1).getType() instanceof SetType
            ? compiler.compileList(call.getArg(1), false)
            : compiler.compileScalar(call.getArg(1), false);
        final Calc body = compiler.compileScalar(call.getArg(2), false);
        return new GenericCalc(call, new Calc[] {value, body}) {
            @Override
            public Object evaluate(Evaluator evaluator) {
                return body.evaluate(((RolapEvaluator) evaluator).bindValue(name, value.evaluate(evaluator)));
            }
        };
    }

    private static class BoundResolver extends ResolverBase {
        private final int count;

        BoundResolver(String name, int count) {
            super(name, name + "(<String>, ...)", "Reads a value as it was where it was bound", Syntax.Function);
            this.count = count;
        }

        @Override
        public FunDef resolve(Exp[] args, Validator validator, List<Conversion> conversions) {
            // A resolved BoundValue has its name only.
            if (args.length != count && !(count == 2 && args.length == 1)
                || !(args[0] instanceof Literal) || args[0].getCategory() != Category.String)
            {
                return null;
            }
            final int[] parameters = new int[args.length];
            for (int i = 0; i < args.length; i++) {
                parameters[i] = args[i].getCategory();
            }
            final Exp typed = args[args.length - 1];
            final Type type = typed.getType();
            // A measure, or a tuple with one, stands for its value.
            final boolean cell = type instanceof MemberType || type instanceof TupleType;
            return new BoundValueFunDef(getName(), cell ? Category.Numeric : typed.getCategory(),
                cell ? new NumericType() : type, parameters, count == 3);
        }

        @Override
        public boolean requiresExpression(int k) {
            return false;
        }
    }
}

// End BoundValueFunDef.java
