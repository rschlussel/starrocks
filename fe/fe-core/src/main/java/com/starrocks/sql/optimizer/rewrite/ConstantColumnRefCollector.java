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

package com.starrocks.sql.optimizer.rewrite;

import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.operator.Operator;
import com.starrocks.sql.optimizer.operator.OperatorType;
import com.starrocks.sql.optimizer.operator.logical.LogicalAggregationOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalCTEConsumeOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalJoinOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalProjectOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalScanOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalSetOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
import com.starrocks.sql.optimizer.operator.scalar.ArrayOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.scalar.ScalarOperatorRewriteRule;
import com.starrocks.sql.optimizer.rewrite.scalar.SimplifiedPredicateRule;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Proven constant outputs, rather than estimates of a column's number of distinct values. */
public final class ConstantColumnRefCollector {
    public record Facts(Map<ColumnRefOperator, ScalarOperator> constants, boolean mayGenerateNulls) {
        private static final Facts UNKNOWN = new Facts(Map.of(), true);

        public Facts {
            constants = Map.copyOf(constants);
        }
    }

    private static final List<ScalarOperatorRewriteRule> NULLABLE_INPUT_RULES = ScalarOperatorRewriter.DEFAULT_REWRITE_RULES
            .stream().map(rule -> rule instanceof SimplifiedPredicateRule ? new SimplifiedPredicateRule(false) : rule).toList();
    private static final List<ScalarOperatorRewriteRule> NON_NULL_INPUT_RULES = ScalarOperatorRewriter.DEFAULT_REWRITE_RULES
            .stream().map(rule -> rule instanceof SimplifiedPredicateRule ? new SimplifiedPredicateRule(true) : rule).toList();
    private ConstantColumnRefCollector() {
    }

    public static Map<ColumnRefOperator, ScalarOperator> collect(OptExpression expression) {
        return collectFacts(expression).constants();
    }

    public static Facts collectFacts(OptExpression expression) {
        if (!isCompleteTree(expression)) {
            return Facts.UNKNOWN;
        }
        return collectFacts(expression, new IdentityHashMap<>());
    }

    private static Facts collectFacts(OptExpression expression, Map<OptExpression, Facts> cache) {
        Facts previous = cache.get(expression);
        if (previous != null) {
            return previous;
        }
        Facts facts = deriveFacts(expression, expression.getInputs().stream()
                .map(child -> collectFacts(child, cache)).toList());
        cache.put(expression, facts);
        return facts;
    }

    /** A bound memo leaf may hide children; it must never be treated as a complete logical subtree. */
    public static boolean isCompleteTree(OptExpression root) {
        Deque<OptExpression> pending = new ArrayDeque<>();
        Map<OptExpression, Boolean> seen = new IdentityHashMap<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            OptExpression expression = pending.pop();
            if (seen.put(expression, Boolean.TRUE) != null) {
                continue;
            }
            if (expression.getGroupExpression() != null &&
                    expression.getGroupExpression().getInputs().size() != expression.getInputs().size()) {
                return false;
            }
            expression.getInputs().forEach(pending::push);
        }
        return true;
    }

    public static Map<ColumnRefOperator, ScalarOperator> inputConstants(
            OptExpression expression, List<Map<ColumnRefOperator, ScalarOperator>> children) {
        Map<ColumnRefOperator, ScalarOperator> result = new HashMap<>();
        children.forEach(result::putAll);
        Operator op = expression.getOp();
        if (op instanceof LogicalJoinOperator join && join.getJoinType().isOuterJoin() ||
                op.getOpType() == OperatorType.LOGICAL_REPEAT || op.getOpType() == OperatorType.LOGICAL_ASSERT_ONE_ROW ||
                op.getOpType() == OperatorType.LOGICAL_APPLY) {
            // These operators can synthesize NULLs for otherwise constant input columns.
            result.clear();
        } else if (op instanceof LogicalAggregationOperator aggregation) {
            result.keySet().retainAll(aggregation.getGroupingKeys());
        } else if (op instanceof LogicalSetOperator set && !children.isEmpty()) {
            result.clear();
            for (int i = 0; i < set.getOutputColumnRefOp().size(); i++) {
                ScalarOperator value = children.get(0).get(set.getChildOutputColumns().get(0).get(i));
                if (value == null) {
                    continue;
                }
                boolean same = true;
                for (int j = 1; j < children.size(); j++) {
                    same &= value.equals(children.get(j).get(set.getChildOutputColumns().get(j).get(i)));
                }
                if (same) {
                    result.put(set.getOutputColumnRefOp().get(i), value);
                }
            }
        } else if (op instanceof LogicalCTEConsumeOperator consume) {
            Map<ColumnRefOperator, ScalarOperator> inputs = new HashMap<>(result);
            result.clear();
            consume.getCteOutputColumnRefMap().forEach((output, input) -> {
                if (inputs.containsKey(input)) {
                    result.put(output, inputs.get(input));
                }
            });
        } else if (op.getOpType() == OperatorType.LOGICAL_CTE_ANCHOR && children.size() == 2) {
            result.clear();
            result.putAll(children.get(1));
        }
        return result;
    }

    public static Facts deriveFacts(OptExpression expression, List<Facts> children) {
        if (expression.getGroupExpression() != null &&
                expression.getGroupExpression().getInputs().size() != expression.getInputs().size()) {
            return Facts.UNKNOWN;
        }
        Map<ColumnRefOperator, ScalarOperator> inputs = inputConstants(expression,
                children.stream().map(Facts::constants).toList());
        boolean mayGenerateNulls = mayGenerateNulls(expression, children);
        boolean useNullability = !mayGenerateNulls;
        if (expression.getOp() instanceof LogicalValuesOperator values && !values.getRows().isEmpty()) {
            for (int i = 0; i < values.getColumnRefSet().size(); i++) {
                ScalarOperator value = rewrite(values.getRows().get(0).get(i), Map.of());
                boolean same = isConstantValue(value);
                for (int j = 1; same && j < values.getRows().size(); j++) {
                    same = value.equals(rewrite(values.getRows().get(j).get(i), Map.of()));
                }
                if (same) {
                    inputs.put(values.getColumnRefSet().get(i), value);
                }
            }
        }
        Map<ColumnRefOperator, ScalarOperator> output = new HashMap<>();
        Map<ColumnRefOperator, ScalarOperator> expressions = expression.getRowOutputInfo().getColumnRefMap();
        if (expression.getOp().getProjection() != null) {
            // Common expressions can refer to one another; each iteration discovers at least one new constant.
            Map<ColumnRefOperator, ScalarOperator> common = expression.getOp().getProjection().getCommonSubOperatorMap();
            for (int i = 0; i < common.size(); i++) {
                int previousSize = inputs.size();
                common.forEach((column, scalar) -> {
                    ScalarOperator value = rewrite(scalar, inputs, useNullability);
                    if (isConstantValue(value)) {
                        inputs.put(column, value);
                    }
                });
                if (inputs.size() == previousSize) {
                    break;
                }
            }
        }
        expressions.forEach((column, scalar) -> {
            if (scalar instanceof CallOperator call && call.isAggregate()) {
                // An aggregate's value also depends on input existence and multiplicity.
                return;
            }
            ScalarOperator value = inputs.containsKey(column) &&
                    (scalar.equals(column) || expression.getOp() instanceof LogicalCTEConsumeOperator) ? inputs.get(column) :
                    rewrite(scalar, inputs, useNullability);
            if (isConstantValue(value)) {
                output.put(column, value);
            }
        });
        return new Facts(output, mayGenerateNulls);
    }

    public static ScalarOperator rewrite(ScalarOperator scalar, Map<ColumnRefOperator, ScalarOperator> constants) {
        // Without plan facts, column nullability may predate NULL extension or a set operation.
        return rewrite(scalar, constants, false);
    }

    public static ScalarOperator rewrite(ScalarOperator scalar, Map<ColumnRefOperator, ScalarOperator> constants,
                                         boolean useColumnNullability) {
        if (scalar == null) {
            return null;
        }
        if (scalar instanceof CallOperator call && (call.isAggregate() || call.getFunction() == null)) {
            return scalar;
        }
        ScalarOperator result = new ReplaceColumnRefRewriter(constants).rewrite(scalar.clone());
        return new ScalarOperatorRewriter().rewrite(result,
                useColumnNullability ? NON_NULL_INPUT_RULES : NULLABLE_INPUT_RULES);
    }

    public static boolean mayGenerateNulls(OptExpression expression) {
        return collectFacts(expression).mayGenerateNulls();
    }

    /** Inspect this operator only; child facts have already been derived bottom-up. */
    public static boolean mayGenerateNulls(OptExpression expression, List<Facts> children) {
        Operator op = expression.getOp();
        if (op instanceof LogicalJoinOperator join && join.getJoinType().isOuterJoin() ||
                op.getOpType() == OperatorType.LOGICAL_REPEAT || op.getOpType() == OperatorType.LOGICAL_ASSERT_ONE_ROW ||
                op.getOpType() == OperatorType.LOGICAL_APPLY) {
            return true;
        }
        if (op instanceof LogicalScanOperator scan && scan.getColRefToColumnMetaMap().entrySet().stream()
                .anyMatch(entry -> !entry.getKey().isNullable() && entry.getValue().isAllowNull())) {
            return true;
        }
        Map<ColumnRefOperator, ScalarOperator> projection = op instanceof LogicalProjectOperator project ?
                project.getColumnRefMap() : op.getProjection() == null ? Map.of() : op.getProjection().getColumnRefMap();
        if (projection.entrySet().stream().anyMatch(entry -> !entry.getKey().isNullable() && entry.getValue().isNullable())) {
            return true;
        }
        if (op.getProjection() != null && op.getProjection().getCommonSubOperatorMap().entrySet().stream()
                .anyMatch(entry -> !entry.getKey().isNullable() && entry.getValue().isNullable())) {
            return true;
        }
        Map<ColumnRefOperator, CallOperator> calls = op instanceof LogicalAggregationOperator aggregation ?
                aggregation.getAggregations() : op instanceof LogicalWindowOperator window ? window.getWindowCall() : Map.of();
        if (calls.entrySet().stream().anyMatch(entry -> !entry.getKey().isNullable() && entry.getValue().isNullable())) {
            return true;
        }
        if (op instanceof LogicalSetOperator set) {
            for (int i = 0; i < set.getOutputColumnRefOp().size(); i++) {
                if (!set.getOutputColumnRefOp().get(i).isNullable()) {
                    for (List<ColumnRefOperator> child : set.getChildOutputColumns()) {
                        if (child.get(i).isNullable()) {
                            return true;
                        }
                    }
                }
            }
        }
        if (op instanceof LogicalValuesOperator values) {
            for (int i = 0; i < values.getColumnRefSet().size(); i++) {
                if (!values.getColumnRefSet().get(i).isNullable()) {
                    for (List<ScalarOperator> row : values.getRows()) {
                        if (row.get(i).isNullable()) {
                            return true;
                        }
                    }
                }
            }
        }
        return children.stream().anyMatch(Facts::mayGenerateNulls);
    }

    public static boolean isConstantValue(ScalarOperator scalar) {
        if (!(scalar instanceof ConstantOperator || scalar instanceof ArrayOperator)) {
            // Row-independent calls that the FE could not evaluate may still fail or perform work on the BE.
            return false;
        }
        return scalar.getChildren().stream().allMatch(ConstantColumnRefCollector::isConstantValue);
    }
}
