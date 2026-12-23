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

import com.starrocks.sql.ast.JoinOperator;
import com.starrocks.sql.ast.expression.AnalyticWindow;
import com.starrocks.sql.ast.expression.AnalyticWindowBoundary;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.base.Ordering;
import com.starrocks.sql.optimizer.operator.logical.LogicalJoinOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.type.IntegerType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

public class NormalizeConstantWindowKeysRuleTest {
    private final ColumnRefOperator value = new ColumnRefOperator(1, IntegerType.INT, "value", true);
    private final ColumnRefOperator constant = new ColumnRefOperator(2, IntegerType.INT, "constant", false);
    private final ColumnRefOperator output = new ColumnRefOperator(3, IntegerType.INT, "sum", true);
    private final Ordering constantOrder = new Ordering(constant, true, true);

    private OptExpression input() {
        return OptExpression.create(new LogicalValuesOperator(List.of(value, constant), List.of(
                List.of(ConstantOperator.createInt(1), ConstantOperator.createInt(7)),
                List.of(ConstantOperator.createInt(2), ConstantOperator.createInt(7)))));
    }

    private OptExpression window(List<ScalarOperator> partitions, List<Ordering> order, AnalyticWindow frame,
                                 OptExpression input) {
        return OptExpression.create(LogicalWindowOperator.builder()
                .setWindowCall(Map.of(output, new CallOperator("sum", IntegerType.INT, List.of(value))))
                .setPartitionExpressions(partitions).setOrderByElements(order).setEnforceSortColumns(order)
                .setAnalyticWindow(frame).setUseHashBasedPartition(!partitions.isEmpty()).build(), input);
    }

    @Test
    public void testConstantPartitionsBecomeGlobal() {
        LogicalWindowOperator result = NormalizeConstantWindowKeysRule.normalize(
                window(List.of(constant), List.of(), null, input())).getOp().cast();
        assertEquals(List.of(), result.getPartitionExpressions());
        assertFalse(result.isUseHashBasedPartition());
    }

    @Test
    public void testMixedOrderKeepsDirectionAndFrame() {
        Ordering varying = new Ordering(value, false, false);
        AnalyticWindow frame = AnalyticWindow.DEFAULT_WINDOW;
        LogicalWindowOperator result = NormalizeConstantWindowKeysRule.normalize(
                window(List.of(), List.of(constantOrder, varying), frame, input())).getOp().cast();
        assertEquals(List.of(varying), result.getOrderByElements());
        assertEquals(List.of(varying), result.getEnforceSortColumns());
        assertSame(frame, result.getAnalyticWindow());
    }

    @Test
    public void testConstantRangeOrderPreservesWholePeerGroup() {
        LogicalWindowOperator result = NormalizeConstantWindowKeysRule.normalize(
                window(List.of(), List.of(constantOrder), AnalyticWindow.DEFAULT_WINDOW, input())).getOp().cast();
        assertEquals(List.of(), result.getOrderByElements());
        assertEquals(AnalyticWindow.Type.ROWS, result.getAnalyticWindow().getType());
        assertEquals(AnalyticWindowBoundary.BoundaryType.UNBOUNDED_PRECEDING,
                result.getAnalyticWindow().getLeftBoundary().getBoundaryType());
        assertEquals(AnalyticWindowBoundary.BoundaryType.UNBOUNDED_FOLLOWING,
                result.getAnalyticWindow().getRightBoundary().getBoundaryType());
    }

    @Test
    public void testRangeOffsetsKeepTheExecutionColumnWithoutSorting() {
        AnalyticWindow frame = new AnalyticWindow(AnalyticWindow.Type.RANGE,
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.FOLLOWING, new IntLiteral(1)),
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.FOLLOWING, new IntLiteral(2)));
        LogicalWindowOperator result = NormalizeConstantWindowKeysRule.normalize(
                window(List.of(), List.of(constantOrder), frame, input())).getOp().cast();
        assertEquals(List.of(constantOrder), result.getOrderByElements());
        assertEquals(List.of(), result.getEnforceSortColumns());
        assertSame(frame, result.getAnalyticWindow());
    }

    @Test
    public void testRowsFrameAndOuterJoinNullExtensionArePreserved() {
        AnalyticWindow frame = new AnalyticWindow(AnalyticWindow.Type.ROWS,
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.PRECEDING, new IntLiteral(1)),
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.CURRENT_ROW, null));
        LogicalWindowOperator result = NormalizeConstantWindowKeysRule.normalize(
                window(List.of(), List.of(constantOrder), frame, input())).getOp().cast();
        assertSame(frame, result.getAnalyticWindow());
        OptExpression join = OptExpression.create(new LogicalJoinOperator(JoinOperator.LEFT_OUTER_JOIN, null), input(),
                OptExpression.create(new LogicalValuesOperator(List.of(output),
                        List.of(List.of(ConstantOperator.createInt(7))))));
        OptExpression original = window(List.of(), List.of(new Ordering(output, true, true)), frame, join);
        assertSame(original, NormalizeConstantWindowKeysRule.normalize(original));
    }
}
