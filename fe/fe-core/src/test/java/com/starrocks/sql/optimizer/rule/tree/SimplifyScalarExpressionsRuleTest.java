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
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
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

    @Test
    public void testNullableOuterJoinAndStaleAliasKeepCoalesceFallback() {
        ColumnRefOperator notNull = new ColumnRefOperator(4, IntegerType.INT, "not_null", false);
        Function function = new Function(new FunctionName("coalesce"), new Type[] {IntegerType.INT}, IntegerType.INT, true);
        CallOperator coalesce = new CallOperator("coalesce", IntegerType.INT,
                List.of(notNull, ConstantOperator.createInt(7)), function);
        OptExpression join = OptExpression.create(new LogicalJoinOperator(JoinOperator.LEFT_OUTER_JOIN, null),
                values(value, ConstantOperator.createInt(1)), values(notNull, ConstantOperator.createInt(2)));
        OptExpression project = OptExpression.create(new LogicalProjectOperator(Map.of(output, coalesce)), join);
        LogicalProjectOperator result = new SimplifyScalarExpressionsRule().rewrite(project, null).getOp().cast();
        assertInstanceOf(CallOperator.class, result.getColumnRefMap().get(output));

        OptExpression varying = OptExpression.create(new LogicalValuesOperator(List.of(value), List.of(
                List.of(ConstantOperator.createInt(1)), List.of(ConstantOperator.createNull(IntegerType.INT)))));
        OptExpression staleAlias = OptExpression.create(new LogicalProjectOperator(Map.of(notNull, value)), varying);
        project = OptExpression.create(new LogicalProjectOperator(Map.of(output, coalesce)), staleAlias);
        result = new SimplifyScalarExpressionsRule().rewrite(project, null).getOp().cast();
        assertInstanceOf(CallOperator.class, result.getColumnRefMap().get(output));
    }

    @Test
    public void testStaleUnionAndValuesNullabilityKeepFallbacks() {
        ColumnRefOperator notNull = new ColumnRefOperator(4, IntegerType.INT, "not_null", false);
        ColumnRefOperator unionOutput = new ColumnRefOperator(5, IntegerType.INT, "stale_union", false);
        OptExpression nullable = OptExpression.create(new LogicalValuesOperator(List.of(value), List.of(
                List.of(ConstantOperator.createNull(IntegerType.INT)), List.of(ConstantOperator.createInt(2)))));
        OptExpression union = OptExpression.create(new LogicalUnionOperator(List.of(unionOutput),
                List.of(List.of(notNull), List.of(value)), true), values(notNull, ConstantOperator.createInt(1)), nullable);
        OptExpression staleValues = OptExpression.create(new LogicalValuesOperator(List.of(unionOutput), List.of(
                List.of(ConstantOperator.createNull(IntegerType.INT)), List.of(ConstantOperator.createInt(2)))));
        for (OptExpression input : List.of(union, staleValues)) {
            assertTrue(ConstantColumnRefCollector.mayGenerateNulls(input));
            for (String name : List.of("coalesce", "ifnull")) {
                Function function = new Function(new FunctionName(name),
                        new Type[] {IntegerType.INT, IntegerType.INT}, IntegerType.INT, true);
                CallOperator fallback = new CallOperator(name, IntegerType.INT,
                        List.of(unionOutput, ConstantOperator.createInt(7)), function);
                OptExpression project = OptExpression.create(new LogicalProjectOperator(Map.of(output, fallback)), input);
                LogicalProjectOperator result = new SimplifyScalarExpressionsRule().rewrite(project, null).getOp().cast();
                assertInstanceOf(CallOperator.class, result.getColumnRefMap().get(output));
            }
        }
    }

    @Test
    public void testStaleAggregateAndWindowNullabilityKeepFallbacks() {
        ColumnRefOperator source = new ColumnRefOperator(4, IntegerType.BIGINT, "source", false);
        ColumnRefOperator stale = new ColumnRefOperator(5, IntegerType.BIGINT, "stale", false);
        ColumnRefOperator resultColumn = new ColumnRefOperator(6, IntegerType.BIGINT, "result", true);
        AggregateFunction sumFunction = new AggregateFunction(new FunctionName("sum"), List.of(IntegerType.BIGINT),
                IntegerType.BIGINT, IntegerType.BIGINT, false);
        CallOperator sum = new CallOperator("sum", IntegerType.BIGINT, List.of(source), sumFunction);
        OptExpression empty = OptExpression.create(new LogicalValuesOperator(List.of(source)));
        OptExpression aggregate = OptExpression.create(new LogicalAggregationOperator(AggType.GLOBAL,
                List.of(), Map.of(stale, sum)), empty);
        Function leadFunction = new Function(new FunctionName("lead"),
                new Type[] {IntegerType.BIGINT}, IntegerType.BIGINT, false);
        CallOperator lead = new CallOperator("lead", IntegerType.BIGINT, List.of(source), leadFunction);
        OptExpression window = OptExpression.create(LogicalWindowOperator.builder().setWindowCall(Map.of(stale, lead))
                .setPartitionExpressions(List.of()).setOrderByElements(List.of()).setEnforceSortColumns(List.of()).build(),
                OptExpression.create(new LogicalValuesOperator(List.of(source), List.of(
                        List.of(ConstantOperator.createBigint(1)), List.of(ConstantOperator.createBigint(2))))));
        for (OptExpression input : List.of(aggregate, window)) {
            assertTrue(ConstantColumnRefCollector.mayGenerateNulls(input));
            for (String name : List.of("coalesce", "ifnull")) {
                Function function = new Function(new FunctionName(name),
                        new Type[] {IntegerType.BIGINT, IntegerType.BIGINT}, IntegerType.BIGINT, false);
                CallOperator fallback = new CallOperator(name, IntegerType.BIGINT,
                        List.of(stale, ConstantOperator.createBigint(7)), function);
                OptExpression project = OptExpression.create(new LogicalProjectOperator(Map.of(resultColumn, fallback)), input);
                LogicalProjectOperator result = new SimplifyScalarExpressionsRule().rewrite(project, null).getOp().cast();
                assertInstanceOf(CallOperator.class, result.getColumnRefMap().get(resultColumn));
            }
        }
        AggregateFunction countFunction = new AggregateFunction(new FunctionName("count"), List.of(),
                IntegerType.BIGINT, IntegerType.BIGINT, false);
        countFunction.setIsNullable(false);
        CallOperator count = new CallOperator("count", IntegerType.BIGINT, List.of(), countFunction);
        OptExpression countInput = OptExpression.create(new LogicalAggregationOperator(AggType.GLOBAL,
                List.of(), Map.of(stale, count)), empty);
        assertEquals(false, ConstantColumnRefCollector.mayGenerateNulls(countInput));
    }
}
