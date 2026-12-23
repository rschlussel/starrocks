// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.sql.optimizer.rule.tree;

import com.starrocks.catalog.AggregateFunction;
import com.starrocks.catalog.Function;
import com.starrocks.catalog.FunctionName;
import com.starrocks.sql.ast.JoinOperator;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.operator.AggType;
import com.starrocks.sql.optimizer.operator.Projection;
import com.starrocks.sql.optimizer.operator.logical.LogicalAggregationOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalAssertOneRowOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalJoinOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalLimitOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalProjectOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalUnionOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector;
import com.starrocks.type.BooleanType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.Type;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SimplifyScalarExpressionsRuleTest {
    private final ColumnRefOperator value = new ColumnRefOperator(1, IntegerType.INT, "value", true);
    private final ColumnRefOperator flag = new ColumnRefOperator(2, BooleanType.BOOLEAN, "flag", true);
    private final ColumnRefOperator output = new ColumnRefOperator(3, IntegerType.INT, "output", true);

    private ScalarOperator conditional() {
        Function function = new Function(new FunctionName("if"),
                new Type[] {BooleanType.BOOLEAN, IntegerType.INT, IntegerType.INT}, IntegerType.INT, false);
        return new CallOperator("if", IntegerType.INT, List.of(flag, ConstantOperator.createInt(7), value), function);
    }

    private OptExpression values(ColumnRefOperator column, ScalarOperator constant) {
        return OptExpression.create(new LogicalValuesOperator(List.of(column), List.of(List.of(constant))));
    }

    @Test
    public void testConstantThroughLimitAndEmbeddedProjection() {
        LogicalLimitOperator limit = LogicalLimitOperator.global(2, 0);
        limit.setProjection(new Projection(Map.of(flag, ConstantOperator.TRUE, value, value)));
        OptExpression input = OptExpression.create(new LogicalProjectOperator(Map.of(output, conditional())),
                OptExpression.create(limit, values(value, ConstantOperator.createInt(1))));
        OptExpression result = new SimplifyScalarExpressionsRule().rewrite(input, null);
        LogicalProjectOperator project = result.getOp().cast();
        assertEquals(ConstantOperator.createInt(7), project.getColumnRefMap().get(output));
        assertEquals(2, result.inputAt(0).getOp().getLimit());
    }

    @Test
    public void testDoNotPropagateNullableOuterJoinSide() {
        OptExpression join = OptExpression.create(new LogicalJoinOperator(JoinOperator.LEFT_OUTER_JOIN, null),
                values(value, ConstantOperator.createInt(1)), values(flag, ConstantOperator.TRUE));
        OptExpression input = OptExpression.create(new LogicalProjectOperator(Map.of(output, conditional())), join);
        LogicalProjectOperator result = new SimplifyScalarExpressionsRule().rewrite(input, null).getOp().cast();
        CallOperator call = assertInstanceOf(CallOperator.class, result.getColumnRefMap().get(output));
        assertEquals(flag, call.getChild(0));
        assertTrue(ConstantColumnRefCollector.collect(join).isEmpty());
    }

    @Test
    public void testDoNotPropagateAcrossScalarSubqueryAssertion() {
        OptExpression assertion = OptExpression.create(LogicalAssertOneRowOperator.createLessEqOne("subquery"),
                values(flag, ConstantOperator.TRUE));
        assertTrue(ConstantColumnRefCollector.collect(assertion).isEmpty());
    }

    @Test
    public void testDoNotTreatAggregateOfConstantAsConstantOutput() {
        // Bind a real aggregate function: its empty-input value is not its constant argument.
        CallOperator count = new CallOperator("count", IntegerType.BIGINT, List.of(ConstantOperator.createInt(1)),
                new AggregateFunction(new FunctionName("count"), List.of(IntegerType.INT),
                        IntegerType.BIGINT, IntegerType.BIGINT, false));
        LogicalAggregationOperator aggregation = new LogicalAggregationOperator(AggType.GLOBAL, List.of(), Map.of(output, count));
        assertTrue(ConstantColumnRefCollector.collect(OptExpression.create(aggregation,
                values(value, ConstantOperator.createInt(1)))).isEmpty());
    }

    @Test
    public void testUnionRequiresTheSameConstantInEveryBranch() {
        ColumnRefOperator other = new ColumnRefOperator(4, IntegerType.INT, "other", true);
        LogicalUnionOperator union = new LogicalUnionOperator(List.of(output), List.of(List.of(value), List.of(other)), true);
        for (int second : List.of(1, 2)) {
            OptExpression input = OptExpression.create(union, values(value, ConstantOperator.createInt(1)),
                    values(other, ConstantOperator.createInt(second)));
            Map<ColumnRefOperator, ScalarOperator> constants = ConstantColumnRefCollector.collect(input);
            assertEquals(second == 1 ? Map.of(output, ConstantOperator.createInt(1)) : Map.of(), constants);
        }
    }

    @Test
    public void testNoChangeReturnsTheOriginalExpression() {
        OptExpression input = values(value, ConstantOperator.createInt(1));
        assertSame(input, new SimplifyScalarExpressionsRule().rewrite(input, null));
    }
}
