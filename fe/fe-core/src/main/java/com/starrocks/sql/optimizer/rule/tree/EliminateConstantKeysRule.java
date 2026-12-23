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
import com.starrocks.catalog.FunctionSet;
import com.starrocks.common.profile.Timer;
import com.starrocks.common.profile.Tracers;
import com.starrocks.sql.analyzer.FunctionAnalyzer;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.base.ColumnRefSet;
import com.starrocks.sql.optimizer.base.Ordering;
import com.starrocks.sql.optimizer.operator.Operator;
import com.starrocks.sql.optimizer.operator.OperatorBuilderFactory;
import com.starrocks.sql.optimizer.operator.OperatorType;
import com.starrocks.sql.optimizer.operator.Projection;
import com.starrocks.sql.optimizer.operator.SortPhase;
import com.starrocks.sql.optimizer.operator.TopNType;
import com.starrocks.sql.optimizer.operator.logical.LogicalAggregationOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalFilterOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalLimitOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalTopNOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalWindowOperator;
import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector.Facts;
import com.starrocks.sql.optimizer.rewrite.ReplaceColumnRefRewriter;
import com.starrocks.sql.optimizer.rule.RuleSet;
import com.starrocks.sql.optimizer.rule.RuleType;
import com.starrocks.sql.optimizer.task.TaskContext;
import com.starrocks.sql.optimizer.task.TaskScheduler;
import com.starrocks.thrift.TFunctionBinaryType;
import com.starrocks.type.Type;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Remove relational work made redundant by scalar constants, including constants behind column references. */
public class EliminateConstantKeysRule implements TreeRewriteRule {
    private record Result(OptExpression expression, Facts facts) {
    }

    private boolean changed;
    private final boolean allowProjects;

    public EliminateConstantKeysRule() {
        this(true);
    }

    public EliminateConstantKeysRule(boolean allowProjects) {
        this.allowProjects = allowProjects;
    }

    @Override
    public OptExpression rewrite(OptExpression root, TaskContext context) {
        try (Timer ignored = Tracers.watchScope(Tracers.Module.OPTIMIZER, "EliminateConstantKeys")) {
            if (!ConstantColumnRefCollector.isCompleteTree(root)) {
                return root;
            }
            OptExpression original = root;
            while (true) {
                if (context != null) {
                    context.getOptimizerContext().checkTimeout();
                }
                changed = false;
                root = visit(root, context, new IdentityHashMap<>(), new SimplifyScalarExpressionsRule()).expression();
                if (changed && allowProjects && context != null && root.getOp().getOpType() == OperatorType.LOGICAL) {
                    SimplifyScalarExpressionsRule.refreshProperties(root);
                    ColumnRefSet previousRequired = context.getRequiredColumns();
                    try {
                        context.setRequiredColumns(new ColumnRefSet(root.inputAt(0).getRowOutputInfo().getOutputColRefs()));
                        TaskScheduler scheduler = TaskScheduler.create();
                        scheduler.rewriteIterative(root, context, RuleSet.PRUNE_EMPTY_OPERATOR_RULES);
                        scheduler.rewriteOnce(root, context, RuleSet.PRUNE_COLUMNS_RULES);
                    } finally {
                        context.setRequiredColumns(previousRequired);
                    }
                } else {
                    break;
                }
                // Only scheduler pruning requires another traversal; facts flow through local rewrites in this pass.
            }
            if (root != original && context != null) {
                SimplifyScalarExpressionsRule.refreshProperties(root);
            }
            return root;
        }
    }

    private boolean enabled(TaskContext context, RuleType rule) {
        return context == null || !context.getOptimizerContext().getOptimizerOptions().isRuleDisable(rule);
    }

    private Result visit(OptExpression expression, TaskContext context, Map<OptExpression, Result> cache,
                         SimplifyScalarExpressionsRule scalarRule) {
        Result previous = cache.get(expression);
        if (previous != null) {
            return previous;
        }
        List<Result> children = expression.getInputs().stream().map(child -> visit(child, context, cache, scalarRule)).toList();
        List<OptExpression> inputs = children.stream().map(Result::expression).toList();
        List<Facts> childFacts = children.stream().map(Result::facts).toList();
        OptExpression scalar = scalarRule.rewriteNode(SimplifyScalarExpressionsRule.withInputs(expression, inputs), childFacts);
        OptExpression normalized = rewriteNode(scalar, childFacts, context);
        // Revisit only newly created nodes. Unchanged children reuse their results, including across removed operators.
        Result result = normalized == scalar ? new Result(scalar, ConstantColumnRefCollector.deriveFacts(scalar, childFacts)) :
                visit(normalized, context, cache, scalarRule);
        cache.put(expression, result);
        cache.put(result.expression(), result);
        return result;
    }

    private OptExpression rewriteNode(OptExpression expression, List<Facts> childFacts, TaskContext context) {
        List<OptExpression> inputs = expression.getInputs();
        Map<ColumnRefOperator, ScalarOperator> constants = childFacts.isEmpty() ? Map.of() : childFacts.get(0).constants();
        Operator op = expression.getOp();
        if (op instanceof LogicalWindowOperator && enabled(context, RuleType.TF_NORMALIZE_CONSTANT_WINDOW_KEYS)) {
            OptExpression normalized = NormalizeConstantWindowKeysRule.normalize(expression, constants);
            if (normalized != expression) {
                changed = true;
                expression = normalized;
                op = normalized.getOp();
            }
        }
        if (enabled(context, RuleType.TF_CAST_TO_EMPTY) && op.getPredicate() != null &&
                op.getPredicate().isConstantNullOrFalse()) {
            changed = true;
            return OptExpression.create(new LogicalValuesOperator(expression.getRowOutputInfo().getOutputColRefs()));
        }
        if (enabled(context, RuleType.TF_PRUNE_TRUE_FILTER) && op.getPredicate() != null &&
                op.getPredicate().isConstantTrue()) {
            changed = true;
            if (op instanceof LogicalFilterOperator) {
                OptExpression result = expression.inputAt(0);
                if (op.hasLimit()) {
                    result = OptExpression.create(LogicalLimitOperator.global(op.getLimit(), 0), result);
                }
                return applyProjection(result, op.getProjection());
            }
            op = OperatorBuilderFactory.build(op).withOperator(op).setPredicate(null).build();
            expression = OptExpression.create(op, inputs);
        }
        if (op instanceof LogicalTopNOperator topN && enabled(context, RuleType.TF_ELIMINATE_CONSTANT_SORT_KEYS)) {
            return pruneSort(expression, topN, constants);
        }
        if (op instanceof LogicalAggregationOperator aggregation && !aggregation.isSplit()) {
            if (enabled(context, RuleType.TF_ELIMINATE_CONSTANT_AGG_ORDER_KEYS)) {
                Map<ColumnRefOperator, CallOperator> calls = new HashMap<>();
                aggregation.getAggregations().forEach((column, call) ->
                        calls.put(column, pruneAggregateOrdering(call, constants)));
                if (!calls.equals(aggregation.getAggregations())) {
                    changed = true;
                    aggregation = LogicalAggregationOperator.builder().withOperator(aggregation).setAggregations(calls).build();
                    expression = OptExpression.create(aggregation, inputs);
                }
            }
            if (enabled(context, RuleType.TF_PRUNE_GROUP_BY_KEYS) &&
                    (context == null || !context.getOptimizerContext().getSessionVariable().isGroupedRangeScan())) {
                return pruneGrouping(expression, aggregation, constants,
                        !ConstantColumnRefCollector.mayGenerateNulls(expression, childFacts));
            }
        } else if (op instanceof LogicalWindowOperator window && !window.isInputIsBinary() &&
                enabled(context, RuleType.TF_ELIMINATE_CONSTANT_AGG_ORDER_KEYS)) {
            Map<ColumnRefOperator, CallOperator> calls = new HashMap<>();
            window.getWindowCall().forEach((column, call) -> calls.put(column, pruneAggregateOrdering(call, constants)));
            if (!calls.equals(window.getWindowCall())) {
                changed = true;
                return OptExpression.create(LogicalWindowOperator.builder().withOperator(window)
                        .setWindowCall(calls).build(), inputs);
            }
        }
        return expression;
    }

    private OptExpression pruneSort(OptExpression expression, LogicalTopNOperator topN,
                                   Map<ColumnRefOperator, ScalarOperator> constants) {
        if (topN.isSplit() || topN.isPerPipeline() || topN.getSortPhase() != SortPhase.FINAL ||
                topN.getTopNType() != TopNType.ROW_NUMBER ||
                topN.getPartitionByColumns() != null && !topN.getPartitionByColumns().isEmpty() ||
                topN.getPartitionPreAggCall() != null && !topN.getPartitionPreAggCall().isEmpty()) {
            return expression;
        }
        List<Ordering> order = topN.getOrderByElements().stream()
                .filter(key -> !constants.containsKey(key.getColumnRef())).toList();
        if (order.size() == topN.getOrderByElements().size()) {
            return expression;
        }
        changed = true;
        if (!order.isEmpty()) {
            return OptExpression.create(LogicalTopNOperator.builder().withOperator(topN).setOrderByElements(order).build(),
                    expression.getInputs());
        }
        OptExpression result = expression.inputAt(0);
        if (topN.hasLimit() || topN.hasOffset()) {
            // A GLOBAL limit retains the gather and offset even after the limit-splitting phase has passed.
            result = OptExpression.create(LogicalLimitOperator.global(topN.getLimit(), topN.getOffset()), result);
        }
        if (topN.getPredicate() != null) {
            result = OptExpression.create(new LogicalFilterOperator(topN.getPredicate()), result);
        }
        return applyProjection(result, topN.getProjection());
    }

    private OptExpression applyProjection(OptExpression expression, Projection projection) {
        if (projection == null) {
            return expression;
        }
        Projection child = expression.getOp().getProjection();
        Projection result = projection;
        if (child != null) {
            Map<ColumnRefOperator, ScalarOperator> replacements = new HashMap<>(child.getCommonSubOperatorMap());
            replacements.putAll(child.getColumnRefMap());
            ReplaceColumnRefRewriter rewriter = new ReplaceColumnRefRewriter(replacements);
            Map<ColumnRefOperator, ScalarOperator> columns = new HashMap<>();
            projection.getColumnRefMap().forEach((column, scalar) -> columns.put(column, rewriter.rewrite(scalar.clone())));
            Map<ColumnRefOperator, ScalarOperator> common = new HashMap<>(child.getCommonSubOperatorMap());
            projection.getCommonSubOperatorMap().forEach((column, scalar) ->
                    common.put(column, rewriter.rewrite(scalar.clone())));
            result = new Projection(columns, common,
                    projection.needReuseLambdaDependentExpr() || child.needReuseLambdaDependentExpr());
        }
        Operator op = OperatorBuilderFactory.build(expression.getOp()).withOperator(expression.getOp())
                .setProjection(result).build();
        return OptExpression.create(op, expression.getInputs());
    }

    private OptExpression pruneGrouping(OptExpression expression, LogicalAggregationOperator aggregation,
                                        Map<ColumnRefOperator, ScalarOperator> constants, boolean useNullability) {
        List<ColumnRefOperator> groups = aggregation.getGroupingKeys();
        List<ColumnRefOperator> retained = new ArrayList<>(groups.stream().filter(key -> !constants.containsKey(key)).toList());
        if (retained.size() == groups.size()) {
            return expression;
        }
        if (retained.isEmpty() && (!aggregation.getAggregations().isEmpty() || aggregation.getPredicate() != null)) {
            // GROUP BY constant on empty input emits no rows; global aggregation emits one.
            retained.add(groups.get(0));
        }
        if (retained.size() == groups.size()) {
            return expression;
        }
        Map<ColumnRefOperator, ScalarOperator> replacements = new HashMap<>();
        groups.stream().filter(key -> !retained.contains(key)).forEach(key -> replacements.put(key, constants.get(key)));
        Map<ColumnRefOperator, ScalarOperator> outputs = new HashMap<>();
        if (aggregation.getProjection() == null) {
            groups.forEach(key -> outputs.put(key, replacements.getOrDefault(key, key)));
            aggregation.getAggregations().keySet().forEach(key -> outputs.put(key, key));
        } else {
            aggregation.getProjection().getColumnRefMap().forEach((key, scalar) ->
                    outputs.put(key, ConstantColumnRefCollector.rewrite(scalar, replacements, useNullability)));
        }
        Map<ColumnRefOperator, ScalarOperator> common = new HashMap<>();
        if (aggregation.getProjection() != null) {
            aggregation.getProjection().getCommonSubOperatorMap().forEach((key, scalar) ->
                    common.put(key, ConstantColumnRefCollector.rewrite(scalar, replacements, useNullability)));
        }
        Projection projection = new Projection(outputs, common, aggregation.getProjection() != null &&
                aggregation.getProjection().needReuseLambdaDependentExpr());
        changed = true;
        if (retained.isEmpty()) {
            long limit = aggregation.hasLimit() ? Math.min(1, aggregation.getLimit()) : 1;
            OptExpression result = OptExpression.create(LogicalLimitOperator.global(limit, 0), expression.inputAt(0));
            return applyProjection(result, projection);
        }
        ScalarOperator predicate = ConstantColumnRefCollector.rewrite(aggregation.getPredicate(), replacements, useNullability);
        LogicalAggregationOperator result = LogicalAggregationOperator.builder().withOperator(aggregation)
                .setGroupingKeys(retained)
                .setPartitionByColumns(aggregation.getPartitionByColumns().stream().filter(retained::contains).toList())
                .setPredicate(predicate).setProjection(projection).build();
        return OptExpression.create(result, expression.getInputs());
    }

    private CallOperator pruneAggregateOrdering(CallOperator call, Map<ColumnRefOperator, ScalarOperator> constants) {
        if (!(call.getFunction() instanceof AggregateFunction function) ||
                function.getBinaryType() != TFunctionBinaryType.BUILTIN ||
                !(FunctionSet.ARRAY_AGG.equals(call.getFnName()) || FunctionSet.GROUP_CONCAT.equals(call.getFnName())) ||
                function.getIsAscOrder() == null || function.getIsAscOrder().isEmpty() || function.getNullsFirst() == null ||
                function.getArgs().length != call.getChildren().size() ||
                function.getIsAscOrder().size() > call.getChildren().size()) {
            return call;
        }
        int firstOrder = call.getChildren().size() - function.getIsAscOrder().size();
        List<ScalarOperator> arguments = new ArrayList<>(call.getChildren().subList(0, firstOrder));
        List<Type> types = new ArrayList<>(List.of(function.getArgs()).subList(0, firstOrder));
        List<Boolean> directions = new ArrayList<>();
        List<Boolean> nullsFirst = new ArrayList<>();
        for (int i = firstOrder; i < call.getChildren().size(); i++) {
            if (!ConstantColumnRefCollector.isConstantValue(ConstantColumnRefCollector.rewrite(call.getChild(i), constants))) {
                arguments.add(call.getChild(i));
                types.add(function.getArgs()[i]);
                directions.add(function.getIsAscOrder().get(i - firstOrder));
                nullsFirst.add(function.getNullsFirst().get(i - firstOrder));
            }
        }
        if (arguments.size() == call.getChildren().size()) {
            return call;
        }
        AggregateFunction rewrittenFunction = (AggregateFunction) function.copy();
        rewrittenFunction.setArgsType(types.toArray(Type[]::new));
        rewrittenFunction.setIsAscOrder(directions);
        rewrittenFunction.setNullsFirst(nullsFirst);
        rewrittenFunction.setIntermediateType(FunctionAnalyzer.getArrayAggGroupConcatIntermediateType(
                call.getFnName(), rewrittenFunction.getArgs(), directions).second);
        CallOperator rewritten = (CallOperator) call.clone();
        rewritten.getChildren().clear();
        rewritten.getChildren().addAll(arguments);
        rewritten.setFunction(rewrittenFunction);
        return rewritten;
    }
}
