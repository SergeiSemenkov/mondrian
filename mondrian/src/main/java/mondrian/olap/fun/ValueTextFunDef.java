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
import mondrian.calc.impl.GenericCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.olap.type.StringType;
import mondrian.rolap.RolapUtil;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

/**
 * <code>ValueText(value)</code>: any value as text, as DAX's <code>&amp;</code> takes it: a number in its shortest
 * form, nothing for a blank. MDX's <code>||</code> takes text only. A system function, written by the DAX module.
 */
class ValueTextFunDef extends FunDefBase {

    static final Resolver RESOLVER = new ResolverBase(
        "ValueText", "ValueText(<Value>)", "Returns any value as text, a blank as none", Syntax.Function)
    {
        @Override
        public FunDef resolve(Exp[] args, Validator validator, List<Conversion> conversions) {
            return args.length == 1 ? new ValueTextFunDef(args[0].getCategory()) : null;
        }
    };

    private ValueTextFunDef(int category) {
        super("ValueText", "ValueText(<Value>)", "Returns any value as text, a blank as none", Syntax.Function,
            Category.String, new int[] {category});
    }

    @Override
    public Exp createCall(Validator validator, Exp[] args) {
        return new ResolvedFunCall(this, args, new StringType());
    }

    @Override
    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final Calc value = compiler.compileScalar(call.getArg(0), false);
        return new GenericCalc(call, new Calc[] {value}) {
            @Override
            public Object evaluate(Evaluator evaluator) {
                return text(value.evaluate(evaluator));
            }
        };
    }

    private static String text(Object value) {
        if (Ties.isBlank(value) || value == RolapUtil.valueNotReadyException) {
            return "";
        }
        if (value instanceof RuntimeException) {
            throw (RuntimeException) value;
        }
        if (!(value instanceof Number)) {
            return value.toString();
        }
        final double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)) {
            return value.toString();
        }
        final BigDecimal exact = value instanceof Double || value instanceof Float
            ? new BigDecimal(number).round(new MathContext(15)) : new BigDecimal(value.toString());
        return exact.signum() == 0 ? "0" : exact.stripTrailingZeros().toPlainString();
    }
}

// End ValueTextFunDef.java
