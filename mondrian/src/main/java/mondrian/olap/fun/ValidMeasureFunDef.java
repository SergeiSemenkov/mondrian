/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2002-2017 Hitachi Vantara and others
// All Rights Reserved.
*/
package mondrian.olap.fun;

import mondrian.calc.*;
import mondrian.calc.impl.GenericCalc;
import mondrian.mdx.ResolvedFunCall;
import mondrian.olap.*;
import mondrian.olap.type.TypeUtil;
import mondrian.resource.MondrianResource;
import mondrian.rolap.AggregatedSetMember;
import mondrian.rolap.*;

import java.util.*;

/**
 * Definition of the <code>ValidMeasure</code> MDX function.
 *
 * <p>Returns a valid measure in a virtual cube by forcing inapplicable
 * dimensions to their top level.
 *
 * <p>Syntax:
 * <blockquote><code>
 * ValidMeasure(&lt;Tuple&gt;)
 * </code></blockquote>
 *
 * @author kwalker, mpflug
 */
public class ValidMeasureFunDef extends FunDefBase
{
    static final ValidMeasureFunDef instance = new ValidMeasureFunDef();

    private ValidMeasureFunDef() {
        super(
            "ValidMeasure",
                "Returns a valid measure in a virtual cube by forcing inapplicable dimensions to their top level.",
                "fnt");
    }

    public Calc compileCall(ResolvedFunCall call, ExpCompiler compiler) {
        final Calc calc;
        final Exp arg = call.getArg(0);
        if (TypeUtil.couldBeMember(arg.getType())) {
            calc = compiler.compileMember(arg);
        } else {
            calc = compiler.compileTuple(arg);
        }
        return new CalcImpl(call, calc);
    }

    private static class CalcImpl
        extends GenericCalc
    {
        private final Calc calc;

        public CalcImpl(ResolvedFunCall call, Calc calc) {
            super(call);
            this.calc = calc;
        }

        /**
         * The context moves for this measure only. It was left moved until engine .144: in
         * {@code ValidMeasure(a) + b} or {@code IIf(ValidMeasure(a) > 0, b, NULL)}, b was the
         * total over the dimensions that a has not.
         */
        public Object evaluate(Evaluator evaluator) {
            final int savepoint = evaluator.savepoint();
            try {
                return evaluateInContext(evaluator);
            } finally {
                evaluator.restore(savepoint);
            }
        }

        private Object evaluateInContext(Evaluator evaluator) {
            RolapCube baseCube;
            RolapCube virtualCube = (RolapCube) evaluator.getCube();
            final List<Member> memberList = getCalcsMembers(evaluator);

            if (memberList == null || memberList.size() == 0) {
              // there are no members in the ValidMeasure
              return null;
            }

            if (!virtualCube.isVirtual()) {
                // this is not a virtual cube,
                // there's nothing for ValidMeasure to do.
                // just evaluate sub-expression
                evaluator.setContext(memberList.toArray(
                    new Member[memberList.size()]));
                return evaluator.evaluateCurrent();
            }
            // find the measure in the tuple
            int measurePosition = -1;
            for (int i = 0; i < memberList.size(); i++) {
                if (memberList.get(i).getDimension().isMeasures()) {
                    measurePosition = i;
                    break;
                }
            }

            final Member vcMeasure = memberList.get(measurePosition);

            if (!RolapVirtualCubeMeasure.class
                .isAssignableFrom(vcMeasure.getClass()))
            {
                // Cannot use calculated members in ValidMeasure.
                throw MondrianResource.instance()
                    .ValidMeasureUsingCalculatedMember
                    .ex(vcMeasure.getUniqueName());
            }

            baseCube = ((RolapVirtualCubeMeasure)vcMeasure).getCube();

            List<Dimension> vMinusBDimensions =
                getDimensionsToForceToAllLevel(
                    virtualCube, baseCube, memberList);
            // declare members array and fill in with all needed members
            final List<Member> validMeasureMembers =
                new ArrayList<Member>(memberList);
            // start adding to validMeasureMembers at right place
            for (Dimension vMinusBDimension : vMinusBDimensions) {
                // add default|all member for each hierarchy
                for (final Hierarchy hierarchy
                    : vMinusBDimension.getHierarchies())
                {
                    if (hierarchy.hasAll()) {
                        validMeasureMembers.add(hierarchy.getAllMember());
                    } else {
                        validMeasureMembers.add(hierarchy.getDefaultMember());
                    }
                }
            }
            // this needs to be done before validmeasuremembers are set on the
            // context since calculated members defined on a non joining
            // dimension might have been pulled to default member
            List<Member> calculatedMembers =
                getCalculatedMembersFromContext(
                    evaluator, baseCube.nonJoiningDimensions(virtualCube),
                    memberList);

            evaluator.setContext(validMeasureMembers);
            evaluator.setContext(calculatedMembers);

            return evaluator.evaluateCurrent();
        }

        private List<Member> getCalcsMembers(Evaluator evaluator) {
            List<Member> memberList;
            if (calc.isWrapperFor(MemberCalc.class)) {
                memberList = Collections.singletonList(
                    calc.unwrap(MemberCalc.class).evaluateMember(evaluator));
            } else {
                final Member[] tupleMembers =
                    calc.unwrap((TupleCalc.class)).evaluateTuple(evaluator);
                if (tupleMembers == null) {
                  memberList = null;
                } else {
                  memberList = Arrays.asList(tupleMembers);
                }
            }
            return memberList;
        }

        private List<Member> getCalculatedMembersFromContext(
            Evaluator evaluator,
            Set<Dimension> unrelated,
            List<Member> memberList)
        {
            Member[] currentMembers = evaluator.getMembers();
            List<Member> calculatedMembers = new ArrayList<Member>();
            for (Member currentMember : currentMembers) {
                // A set Aggregate evaluates this measure over (engine .141)
                // restricts nothing on a dimension the measure has not.
                if (currentMember.isCalculated()
                    && !(currentMember instanceof AggregatedSetMember))
                {
                    // A query's own Aggregate(set) neither (engine .142): only
                    // the dimensions of the set that the measure has count.
                    final List<Member> related =
                        AggregatedSetMember.relatedMembers(
                            evaluator, currentMember, unrelated);
                    if (related == null) {
                        calculatedMembers.add(currentMember);
                        continue;
                    }
                    for (Member member : related) {
                        if (!namesHierarchy(memberList, member.getHierarchy())) {
                            calculatedMembers.add(member);
                        }
                    }
                }
            }
            return calculatedMembers;
        }

        /** Whether ValidMeasure's own tuple says where a hierarchy is. */
        private boolean namesHierarchy(List<Member> members, Hierarchy hierarchy) {
            for (Member member : members) {
                if (member.getHierarchy().equals(hierarchy)) {
                    return true;
                }
            }
            return false;
        }

        public Calc[] getCalcs() {
            return new Calc[]{calc};
        }

        private List<Dimension> getDimensionsToForceToAllLevel(
            RolapCube virtualCube,
            RolapCube baseCube,
            List<Member> memberList)
        {
            List<Dimension> vMinusBDimensions = new ArrayList<Dimension>();
            // Remembered per (base cube, virtual cube): it was rebuilt for every cell.
            Set<Dimension> nonJoiningDims =
                baseCube.nonJoiningDimensions(virtualCube);

            for (Dimension nonJoiningDim : nonJoiningDims) {
                if (!isDimInMembersList(memberList, nonJoiningDim)) {
                    vMinusBDimensions.add(nonJoiningDim);
                }
            }
            return vMinusBDimensions;
        }

        private boolean isDimInMembersList(
            List<Member> members,
            Dimension dimension)
        {
            for (Member member : members) {
                if (member.getName().equalsIgnoreCase(dimension.getName())) {
                    return true;
                }
            }
            return false;
        }

        public boolean dependsOn(Hierarchy hierarchy) {
            // depends on all hierarchies
            return butDepends(getCalcs(), hierarchy);
        }
    }
}

// End ValidMeasureFunDef.java
