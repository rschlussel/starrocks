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
import com.starrocks.sql.analyzer.FunctionAnalyzer;
import com.starrocks.sql.ast.JoinOperator;
import com.starrocks.sql.ast.expression.BinaryType;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.base.Ordering;
import com.starrocks.sql.optimizer.operator.AggType;
import com.starrocks.sql.optimizer.operator.Projection;
import com.starrocks.sql.optimizer.operator.SortPhase;
import com.starrocks.sql.optimizer.operator.logical.LogicalAggregationOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalJoinOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalLimitOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalProjectOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalTopNOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.scalar.BinaryPredicateOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.thrift.TFunctionBinaryType;
import com.starrocks.type.ArrayType;
import com.starrocks.type.BooleanType;
import com.starrocks.type.IntegerType;
import com.starrocks.type.StructType;
import com.starrocks.type.Type;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

public class EliminateConstantKeysRuleTest {
    private final ColumnRefOperator value = new ColumnRefOperator(1, IntegerType.INT, "value", true);
    private final ColumnRefOperator constant = new ColumnRefOperator(2, IntegerType.INT, "constant", true);
    private final ColumnRefOperator output = new ColumnRefOperator(3, IntegerType.INT, "output", true);

    private OptExpression input() {
        return OptExpression.create(new LogicalValuesOperator(List.of(value, constant), List.of(
                List.of(ConstantOperator.createInt(1), ConstantOperator.createInt(7)),
                List.of(ConstantOperator.createInt(2), ConstantOperator.createInt(7)))));
    }

    @Test
    public void testRetainVaryingSortKeyAndItsDirection() {
        Ordering varying = new Ordering(value, false, false);
        OptExpression sort = OptExpression.create(new LogicalTopNOperator(List.of(
                new Ordering(constant, true, true), varying)), input());
        LogicalTopNOperator result = new EliminateConstantKeysRule().rewrite(sort, null).getOp().cast();
        assertEquals(List.of(varying), result.getOrderByElements());
    }

    @Test
    public void testAllConstantSortKeepsGlobalLimitOffsetAndProjection() {
        LogicalTopNOperator sort = new LogicalTopNOperator(List.of(new Ordering(constant, true, true)), 10, 5);
        sort.setProjection(new Projection(Map.of(output, value)));
        OptExpression result = new EliminateConstantKeysRule(false).rewrite(OptExpression.create(sort, input()), null);
        LogicalLimitOperator limit = assertInstanceOf(LogicalLimitOperator.class, result.getOp());
        assertEquals(LogicalLimitOperator.Phase.GLOBAL, limit.getPhase());
        assertEquals(10, limit.getLimit());
        assertEquals(5, limit.getOffset());
        assertEquals(Map.of(output, value), limit.getProjection().getColumnRefMap());
    }

    @Test
    public void testDoNotRemoveOuterJoinOrPartialSortKeys() {
        OptExpression join = OptExpression.create(new LogicalJoinOperator(JoinOperator.LEFT_OUTER_JOIN, null),
                input(), OptExpression.create(new LogicalValuesOperator(List.of(output),
                        List.of(List.of(ConstantOperator.createInt(7))))));
        OptExpression sort = OptExpression.create(new LogicalTopNOperator(List.of(new Ordering(output, true, true))), join);
        assertInstanceOf(LogicalTopNOperator.class, new EliminateConstantKeysRule().rewrite(sort, null).getOp());
        LogicalTopNOperator partial = new LogicalTopNOperator(List.of(new Ordering(constant, true, true)), 10, 0,
                SortPhase.PARTIAL);
        assertInstanceOf(LogicalTopNOperator.class,
                new EliminateConstantKeysRule().rewrite(OptExpression.create(partial, input()), null).getOp());
    }

    @Test
    public void testGroupingRetainsConstantOutputs() {
        LogicalAggregationOperator aggregation = new LogicalAggregationOperator(AggType.GLOBAL,
                List.of(value, constant), Map.of());
        LogicalAggregationOperator result = new EliminateConstantKeysRule().rewrite(
                OptExpression.create(aggregation, input()), null).getOp().cast();
        assertEquals(List.of(value), result.getGroupingKeys());
        assertEquals(ConstantOperator.createInt(7), result.getProjection().getColumnRefMap().get(constant));
    }

    @Test
    public void testConstantGroupingPreservesCommonProjectionExpressions() {
        ColumnRefOperator common = new ColumnRefOperator(4, IntegerType.INT, "common", false);
        CallOperator runtime = new CallOperator("rand", IntegerType.INT, List.of());
        LogicalAggregationOperator aggregation = new LogicalAggregationOperator(AggType.GLOBAL, List.of(constant), Map.of());
        aggregation.setProjection(new Projection(Map.of(output, common), Map.of(common, runtime), true));
        OptExpression result = new EliminateConstantKeysRule(false).rewrite(OptExpression.create(aggregation, input()), null);
        LogicalLimitOperator limit = assertInstanceOf(LogicalLimitOperator.class, result.getOp());
        assertEquals(Map.of(output, common), limit.getProjection().getColumnRefMap());
        assertEquals(Map.of(common, runtime), limit.getProjection().getCommonSubOperatorMap());
        assertEquals(true, limit.getProjection().needReuseLambdaDependentExpr());
    }

    @Test
    public void testConstantGroupingPreservesEmptyInput() {
        OptExpression empty = OptExpression.create(new LogicalValuesOperator(List.of(value)));
        OptExpression project = OptExpression.create(new LogicalProjectOperator(Map.of(constant, ConstantOperator.createInt(7))),
                empty);
        LogicalAggregationOperator distinct = new LogicalAggregationOperator(AggType.GLOBAL, List.of(constant), Map.of());
        OptExpression result = new EliminateConstantKeysRule().rewrite(OptExpression.create(distinct, project), null);
        assertInstanceOf(LogicalLimitOperator.class, result.getOp());
        assertSame(empty, result.inputAt(0).inputAt(0));
        CallOperator count = new CallOperator("count", IntegerType.BIGINT, List.of());
        LogicalAggregationOperator grouped = new LogicalAggregationOperator(AggType.GLOBAL, List.of(constant),
                Map.of(new ColumnRefOperator(4, IntegerType.BIGINT, "count", false), count));
        LogicalAggregationOperator retained = new EliminateConstantKeysRule().rewrite(
                OptExpression.create(grouped, project), null).getOp().cast();
        assertEquals(List.of(constant), retained.getGroupingKeys());
    }

    @Test
    public void testAggregateOrderMetadataAndOriginalBinding() {
        List<Boolean> directions = List.of(true, false);
        AggregateFunction function = new AggregateFunction(new FunctionName("array_agg"),
                List.of(IntegerType.INT, IntegerType.INT, IntegerType.INT), new ArrayType(IntegerType.INT),
                FunctionAnalyzer.getArrayAggGroupConcatIntermediateType("array_agg",
                        new Type[] {IntegerType.INT, IntegerType.INT, IntegerType.INT}, directions).second, false);
        function.setBinaryType(TFunctionBinaryType.BUILTIN);
        function.setIsAscOrder(directions);
        function.setNullsFirst(List.of(false, true));
        CallOperator call = new CallOperator("array_agg", function.getReturnType(), List.of(value, constant, value), function);
        ColumnRefOperator arrayOutput = new ColumnRefOperator(4, function.getReturnType(), "array", true);
        LogicalAggregationOperator aggregation = new LogicalAggregationOperator(AggType.GLOBAL, List.of(),
                Map.of(arrayOutput, call));
        LogicalAggregationOperator result = new EliminateConstantKeysRule().rewrite(
                OptExpression.create(aggregation, input()), null).getOp().cast();
        CallOperator rewritten = result.getAggregations().get(arrayOutput);
        AggregateFunction binding = (AggregateFunction) rewritten.getFunction();
        assertEquals(List.of(value, value), rewritten.getChildren());
        assertEquals(List.of(false), binding.getIsAscOrder());
        assertEquals(List.of(true), binding.getNullsFirst());
        assertEquals(2, binding.getArgs().length);
        assertEquals(2, ((StructType) binding.getIntermediateType()).getFields().size());
        assertEquals(3, function.getArgs().length);
        assertEquals(directions, function.getIsAscOrder());
    }

    @Test
    public void testAggregateOrderingKeepsNullExtendedKey() {
        ColumnRefOperator right = new ColumnRefOperator(4, IntegerType.INT, "right", false);
        OptExpression join = OptExpression.create(new LogicalJoinOperator(JoinOperator.LEFT_OUTER_JOIN,
                new BinaryPredicateOperator(BinaryType.EQ, value, right)), input(),
                OptExpression.create(new LogicalValuesOperator(List.of(right),
                        List.of(List.of(ConstantOperator.createInt(1))))));
        Function ifnull = new Function(new FunctionName("ifnull"),
                new Type[] {IntegerType.INT, IntegerType.INT}, IntegerType.INT, false);
        BinaryPredicateOperator key = new BinaryPredicateOperator(BinaryType.EQ_FOR_NULL,
                new CallOperator("ifnull", IntegerType.INT, List.of(right, ConstantOperator.createInt(7)), ifnull),
                new CallOperator("ifnull", IntegerType.INT, List.of(right, ConstantOperator.createInt(8)), ifnull));
        // The key is TRUE for a match and FALSE for an unmatched row, even though right was declared NOT NULL.
        AggregateFunction function = new AggregateFunction(new FunctionName("array_agg"),
                List.of(IntegerType.INT, BooleanType.BOOLEAN), new ArrayType(IntegerType.INT),
                FunctionAnalyzer.getArrayAggGroupConcatIntermediateType("array_agg",
                        new Type[] {IntegerType.INT, BooleanType.BOOLEAN}, List.of(true)).second, false);
        function.setBinaryType(TFunctionBinaryType.BUILTIN);
        function.setIsAscOrder(List.of(true));
        function.setNullsFirst(List.of(true));
        CallOperator call = new CallOperator("array_agg", function.getReturnType(), List.of(value, key), function);
        ColumnRefOperator array = new ColumnRefOperator(5, function.getReturnType(), "array", true);
        LogicalAggregationOperator aggregation = new LogicalAggregationOperator(AggType.GLOBAL, List.of(), Map.of(array, call));
        LogicalAggregationOperator result = new EliminateConstantKeysRule().rewrite(
                OptExpression.create(aggregation, join), null).getOp().cast();
        assertEquals(List.of(value, key), result.getAggregations().get(array).getChildren());
        assertEquals(List.of(true), ((AggregateFunction) result.getAggregations().get(array).getFunction()).getIsAscOrder());
    }
}
