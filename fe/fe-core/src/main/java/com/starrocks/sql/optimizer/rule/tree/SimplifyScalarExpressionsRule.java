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

import com.starrocks.common.profile.Timer;
import com.starrocks.common.profile.Tracers;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.operator.Operator;
import com.starrocks.sql.optimizer.operator.OperatorBuilderFactory;
import com.starrocks.sql.optimizer.operator.Projection;
import com.starrocks.sql.optimizer.operator.logical.LogicalAggregationOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalJoinOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalProjectOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector.Facts;
import com.starrocks.sql.optimizer.task.TaskContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Reconsider scalar expressions after relational rewrites expose constant column definitions. */
public class SimplifyScalarExpressionsRule implements TreeRewriteRule {
    private record Result(OptExpression expression, Facts facts) {
    }

    @Override
    public OptExpression rewrite(OptExpression root, TaskContext taskContext) {
        try (Timer ignored = Tracers.watchScope(Tracers.Module.OPTIMIZER, "SimplifyScalarExpressions")) {
            if (!ConstantColumnRefCollector.isCompleteTree(root)) {
                return root;
            }
            OptExpression result = visit(root, new IdentityHashMap<>()).expression();
            if (result != root && taskContext != null) {
                refreshProperties(result);
            }
            return result;
        }
    }

    static void refreshProperties(OptExpression expression) {
        // Unchanged bound expressions belong to the memo; do not invalidate their shared operator caches.
        if (expression.getGroupExpression() != null) {
            return;
        }
        expression.getInputs().forEach(SimplifyScalarExpressionsRule::refreshProperties);
        expression.setStatistics(null);
        expression.getOp().clearRowOutputInfo();
        expression.deriveLogicalPropertyItself();
        expression.getRowOutputInfo();
    }

    private Result visit(OptExpression expression, Map<OptExpression, Result> cache) {
        Result previous = cache.get(expression);
        if (previous != null) {
            return previous;
        }
        List<OptExpression> inputs = new ArrayList<>();
        List<Facts> childFacts = new ArrayList<>();
        for (OptExpression child : expression.getInputs()) {
            Result result = visit(child, cache);
            inputs.add(result.expression());
            childFacts.add(result.facts());
        }
        OptExpression rewritten = rewriteNode(withInputs(expression, inputs), childFacts);
        Result result = new Result(rewritten, ConstantColumnRefCollector.deriveFacts(rewritten, childFacts));
        cache.put(expression, result);
        return result;
    }

    static OptExpression withInputs(OptExpression expression, List<OptExpression> inputs) {
        if (inputs.equals(expression.getInputs())) {
            return expression;
        }
        Operator op = OperatorBuilderFactory.build(expression.getOp()).withOperator(expression.getOp()).build();
        return OptExpression.create(op, inputs);
    }

    /** Rewrite one complete node using the facts already computed for its rewritten children. */
    OptExpression rewriteNode(OptExpression expression, List<Facts> childFacts) {
        List<Map<ColumnRefOperator, ScalarOperator>> childConstants = childFacts.stream().map(Facts::constants).toList();
        Map<ColumnRefOperator, ScalarOperator> constants =
                ConstantColumnRefCollector.inputConstants(expression, childConstants);
        Operator op = expression.getOp();
        boolean useNullability = !ConstantColumnRefCollector.mayGenerateNulls(expression, childFacts);
        Operator.Builder builder = OperatorBuilderFactory.build(op).withOperator(op);
        boolean changed = false;
        ScalarOperator predicate = ConstantColumnRefCollector.rewrite(op.getPredicate(), constants, useNullability);
        if (!java.util.Objects.equals(predicate, op.getPredicate())) {
            builder.setPredicate(predicate);
            changed = true;
        }
        if (op.getProjection() != null) {
            Map<ColumnRefOperator, ScalarOperator> common = rewriteMap(
                    op.getProjection().getCommonSubOperatorMap(), constants, useNullability);
            Map<ColumnRefOperator, ScalarOperator> projectionConstants = new HashMap<>(constants);
            common.forEach((column, scalar) -> {
                if (ConstantColumnRefCollector.isConstantValue(scalar)) {
                    projectionConstants.put(column, scalar);
                }
            });
            Map<ColumnRefOperator, ScalarOperator> columns = rewriteMap(
                    op.getProjection().getColumnRefMap(), projectionConstants, useNullability);
            if (!columns.equals(op.getProjection().getColumnRefMap()) ||
                    !common.equals(op.getProjection().getCommonSubOperatorMap())) {
                builder.setProjection(new Projection(columns, common, op.getProjection().needReuseLambdaDependentExpr()));
                changed = true;
            }
        }
        if (op instanceof LogicalProjectOperator project) {
            Map<ColumnRefOperator, ScalarOperator> columns = rewriteMap(project.getColumnRefMap(), constants, useNullability);
            if (!columns.equals(project.getColumnRefMap())) {
                ((LogicalProjectOperator.Builder) builder).setColumnRefMap(columns);
                changed = true;
            }
        } else if (op instanceof LogicalJoinOperator join) {
            // ON is evaluated before outer-join NULL extension; the post-join predicate is not.
            Map<ColumnRefOperator, ScalarOperator> onConstants = new HashMap<>();
            childConstants.forEach(onConstants::putAll);
            ScalarOperator on = ConstantColumnRefCollector.rewrite(join.getOnPredicate(), onConstants, useNullability);
            if (!java.util.Objects.equals(on, join.getOnPredicate())) {
                ((LogicalJoinOperator.Builder) builder).setOnPredicate(on);
                changed = true;
            }
        } else if (op instanceof LogicalAggregationOperator aggregation && !aggregation.isSplit()) {
            Map<ColumnRefOperator, ScalarOperator> arguments = new HashMap<>();
            childConstants.forEach(arguments::putAll);
            Map<ColumnRefOperator, CallOperator> calls = rewriteCalls(aggregation.getAggregations(), arguments, useNullability);
            if (!calls.equals(aggregation.getAggregations())) {
                ((LogicalAggregationOperator.Builder) builder).setAggregations(calls);
                changed = true;
            }
        } else if (op instanceof LogicalWindowOperator window && !window.isInputIsBinary()) {
            Map<ColumnRefOperator, CallOperator> calls = rewriteCalls(window.getWindowCall(), constants, useNullability);
            if (!calls.equals(window.getWindowCall())) {
                ((LogicalWindowOperator.Builder) builder).setWindowCall(calls);
                changed = true;
            }
        }
        return changed ? OptExpression.create(builder.build(), expression.getInputs()) : expression;
    }

    private Map<ColumnRefOperator, ScalarOperator> rewriteMap(
            Map<ColumnRefOperator, ScalarOperator> expressions, Map<ColumnRefOperator, ScalarOperator> constants,
            boolean useNullability) {
        Map<ColumnRefOperator, ScalarOperator> result = new HashMap<>();
        expressions.forEach((column, scalar) ->
                result.put(column, ConstantColumnRefCollector.rewrite(scalar, constants, useNullability)));
        return result;
    }

    private Map<ColumnRefOperator, CallOperator> rewriteCalls(
            Map<ColumnRefOperator, CallOperator> calls, Map<ColumnRefOperator, ScalarOperator> constants,
            boolean useNullability) {
        Map<ColumnRefOperator, CallOperator> result = new HashMap<>();
        calls.forEach((column, call) -> {
            List<ScalarOperator> arguments = call.getChildren().stream()
                    .map(argument -> ConstantColumnRefCollector.rewrite(argument, constants, useNullability)).toList();
            if (arguments.equals(call.getChildren())) {
                result.put(column, call);
            } else {
                CallOperator rewritten = (CallOperator) call.clone();
                rewritten.getChildren().clear();
                rewritten.getChildren().addAll(arguments);
                rewritten.setFunction(call.getFunction());
                result.put(column, rewritten);
            }
        });
        return result;
    }
}
