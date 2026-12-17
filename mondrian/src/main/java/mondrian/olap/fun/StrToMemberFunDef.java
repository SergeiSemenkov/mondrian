/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/

package mondrian.olap.fun;

import java.util.Arrays;
import java.util.List;

import mondrian.rolap.RolapEvaluator;

import mondrian.calc.*;
import mondrian.calc.impl.AbstractMemberCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.resource.MondrianResource;

/**
 * Definition of the <code>StrToMember</code> MDX function.
 *
 * <p>Syntax:
 * <blockquote><code>StrToMember(&lt;String Expression&gt;)
 * </code></blockquote>
 */
class StrToMemberFunDef extends FunDefBase {
    public static final FunDef INSTANCE = new StrToMemberFunDef();

    private StrToMemberFunDef() {
        super(
            "StrToMember",
            "Returns a member from a unique name String in MDX format.",
            "fmS");
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final StringCalc memberNameCalc =
            compiler.compileString(call.getArg(0));
        return new AbstractMemberCalc(call, new Calc[] {memberNameCalc}) {
            public Member evaluateMember(Evaluator evaluator) {
                String memberName =
                    memberNameCalc.evaluateString(evaluator);
                if (memberName == null) {
                    throw newEvalException(
                        MondrianResource.instance().NullValue.ex());
                }
                if (!(evaluator instanceof RolapEvaluator)) {
                    return parseMember(evaluator, memberName, null);
                }
                // The member a name stands for is the same for every cell
                // of an execution (the query's schema reader, its role and
                // its calculated members), and each parse looked the name up
                // from the hierarchy's root members, calculated members and
                // role checks included: a calculated measure building a
                // member name per cell spent its time there (Wechsler BI01
                // Kundendashboard, 2026-12-17). A name that resolves to no
                // member is parsed again each time, so its error stays.
                final RolapEvaluator rolapEvaluator =
                    (RolapEvaluator) evaluator;
                final List<Object> key = Arrays.<Object>asList(
                    StrToMemberFunDef.class, memberName);
                Member member =
                    (Member) rolapEvaluator.getExecutionValue(key);
                if (member == null) {
                    member = parseMember(evaluator, memberName, null);
                    if (member != null) {
                        rolapEvaluator.putExecutionValue(key, member);
                    }
                }
                return member;
            }
        };
    }
}

// End StrToMemberFunDef.java
