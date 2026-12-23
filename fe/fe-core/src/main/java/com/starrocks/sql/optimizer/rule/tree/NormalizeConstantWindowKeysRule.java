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

import com.starrocks.sql.ast.expression.AnalyticWindow;
import com.starrocks.sql.ast.expression.AnalyticWindowBoundary;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.base.Ordering;
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Preserve window/frame semantics while removing constant distribution and sort requirements. */
public final class NormalizeConstantWindowKeysRule {
    private NormalizeConstantWindowKeysRule() {
    }

    public static OptExpression normalize(OptExpression expression) {
        if (!ConstantColumnRefCollector.isCompleteTree(expression)) {
            return expression;
        }
        return normalize(expression, ConstantColumnRefCollector.collect(expression.inputAt(0)));
    }

    static OptExpression normalize(OptExpression expression, Map<ColumnRefOperator, ScalarOperator> constants) {
        LogicalWindowOperator window = expression.getOp().cast();
        if (window.isInputIsBinary()) {
            return expression;
        }
        List<ScalarOperator> partitions = window.getPartitionExpressions().stream()
                .filter(key -> !isConstant(key, constants)).toList();
        AnalyticWindow frame = window.getAnalyticWindow();
        boolean rangeOffsets = hasRangeOffsets(frame);
        // RANGE offsets still need a materialized order column to compute bounds, even if all its values agree.
        List<Ordering> order = rangeOffsets ? window.getOrderByElements() : window.getOrderByElements().stream()
                .filter(key -> !isConstant(key.getColumnRef(), constants)).toList();
        List<Ordering> sort = window.getEnforceSortColumns().stream()
                .filter(key -> !isConstant(key.getColumnRef(), constants)).toList();
        if (!window.getOrderByElements().isEmpty() && order.isEmpty() && frame != null &&
                frame.getType() == AnalyticWindow.Type.RANGE) {
            // With no offsets, constant order keys make the entire partition one peer group.
            frame = new AnalyticWindow(AnalyticWindow.Type.ROWS,
                    new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.UNBOUNDED_PRECEDING, null),
                    new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.UNBOUNDED_FOLLOWING, null), frame.getPos());
        }
        if (partitions.equals(window.getPartitionExpressions()) && order.equals(window.getOrderByElements()) &&
                sort.equals(window.getEnforceSortColumns()) && Objects.equals(frame, window.getAnalyticWindow())) {
            return expression;
        }
        LogicalWindowOperator result = LogicalWindowOperator.builder().withOperator(window)
                .setPartitionExpressions(partitions).setOrderByElements(order).setEnforceSortColumns(sort)
                .setAnalyticWindow(frame)
                .setUseHashBasedPartition(window.isUseHashBasedPartition() && !partitions.isEmpty())
                .setForceMergeSort(window.isForceMergeSort() && !partitions.isEmpty())
                .setIsSkewed(window.isSkewed() && !partitions.isEmpty()).build();
        return OptExpression.create(result, expression.getInputs());
    }

    private static boolean isConstant(ScalarOperator key, Map<ColumnRefOperator, ScalarOperator> constants) {
        return ConstantColumnRefCollector.isConstantValue(key) || constants.containsKey(key);
    }

    public static boolean hasRangeOffsets(AnalyticWindow frame) {
        return frame != null && frame.getType() == AnalyticWindow.Type.RANGE &&
                (frame.getLeftBoundary().getBoundaryType().isOffset() ||
                        frame.getRightBoundary().getBoundaryType().isOffset());
    }
}
