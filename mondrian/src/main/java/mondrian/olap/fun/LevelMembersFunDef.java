/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2002-2017 Hitachi Vantara..  All rights reserved.
*/

package mondrian.olap.fun;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import mondrian.calc.*;
import mondrian.calc.impl.AbstractListCalc;
import mondrian.calc.impl.UnaryTupleList;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.Evaluator;
import mondrian.olap.Level;
import mondrian.olap.Member;
import mondrian.rolap.RolapEvaluator;

/**
 * Definition of the <code>&lt;Level&gt;.Members</code> MDX function.
 *
 * @author jhyde
 * @since Jan 17, 2009
 */
public class LevelMembersFunDef extends FunDefBase {
    public static final LevelMembersFunDef INSTANCE = new LevelMembersFunDef();

    private LevelMembersFunDef() {
        super("Members", "Returns the set of members in a level.", "pxl");
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final LevelCalc levelCalc =
            compiler.compileLevel(call.getArg(0));
        return new AbstractListCalc(call, new Calc[] {levelCalc}) {
            public TupleList evaluateList(Evaluator evaluator) {
                Level level = levelCalc.evaluateLevel(evaluator);
                if (evaluator.isNonEmpty()
                    || !(evaluator instanceof RolapEvaluator))
                {
                    // Non-empty members depend on the context
                    return levelMembers(level, evaluator, false);
                }
                // Not non-empty: the level's members as the query's schema
                // reader (its role) sees them, the same for every cell, so
                // built once per execution. A calculated measure that reads
                // EXISTING <level>.Members per row rebuilt the list (read,
                // calculated members removed, hierarchized) for every row
                // and every sort key (Wechsler BI01 Kundendashboard,
                // 2026-12-17). Callers get their own copy.
                final RolapEvaluator rolapEvaluator =
                    (RolapEvaluator) evaluator;
                final List<Object> key = Arrays.<Object>asList(
                    LevelMembersFunDef.class, level,
                    evaluator.getSchemaReader().getRole());
                TupleList members =
                    (TupleList) rolapEvaluator.getExecutionValue(key);
                if (members == null) {
                    members = levelMembers(level, evaluator, false);
                    rolapEvaluator.putExecutionValue(key, members);
                }
                return new UnaryTupleList(
                    new ArrayList<Member>(members.slice(0)));
            }
        };
    }
}

// End LevelMembersFunDef.java
