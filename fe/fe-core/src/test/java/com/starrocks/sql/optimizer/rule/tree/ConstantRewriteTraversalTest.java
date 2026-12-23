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

import com.starrocks.sql.optimizer.Group;
import com.starrocks.sql.optimizer.GroupExpression;
import com.starrocks.sql.optimizer.OptExpression;
import com.starrocks.sql.optimizer.RowOutputInfo;
import com.starrocks.sql.optimizer.base.Ordering;
import com.starrocks.sql.optimizer.operator.Operator;
import com.starrocks.sql.optimizer.operator.logical.LogicalProjectOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalTopNOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalUnionOperator;
import com.starrocks.sql.optimizer.operator.logical.LogicalValuesOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.sql.optimizer.rewrite.ConstantColumnRefCollector;
import com.starrocks.type.IntegerType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ConstantRewriteTraversalTest {
    private final ColumnRefOperator value = new ColumnRefOperator(1, IntegerType.INT, "value", true);

    private static class CountingExpression extends OptExpression {
        private final AtomicInteger accesses;

        CountingExpression(Operator op, AtomicInteger accesses) {
            super(op);
            this.accesses = accesses;
        }

        @Override
        public List<OptExpression> getInputs() {
            accesses.incrementAndGet();
            return super.getInputs();
        }
    }

    private void assertLinearTraversal(Consumer<OptExpression> rewrite) {
        for (int size : List.of(64, 256)) {
            AtomicInteger accesses = new AtomicInteger();
            OptExpression root = new CountingExpression(new LogicalValuesOperator(List.of(value), List.of(
                    List.of(ConstantOperator.createInt(1)), List.of(ConstantOperator.createInt(2)))), accesses);
            for (int i = 0; i < size; i++) {
                OptExpression parent = new CountingExpression(
                        new LogicalTopNOperator(List.of(new Ordering(value, true, true)), 1000 + i, 0), accesses);
                parent.getInputs().add(root);
                root = parent;
            }
            accesses.set(0);
            rewrite.accept(root);
            assertTrue(accesses.get() <= 40 * (size + 1), "Repeated subtree traversal: " + accesses.get());

            List<OptExpression> branches = new ArrayList<>();
            List<List<ColumnRefOperator>> outputs = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                ColumnRefOperator column = new ColumnRefOperator(i + 2, IntegerType.INT, "branch", true);
                branches.add(new CountingExpression(new LogicalValuesOperator(List.of(column), List.of(
                        List.of(ConstantOperator.createInt(1)), List.of(ConstantOperator.createInt(2)))), accesses));
                outputs.add(List.of(column));
            }
            root = new CountingExpression(new LogicalUnionOperator(List.of(value), outputs, true), accesses);
            root.getInputs().addAll(branches);
            accesses.set(0);
            rewrite.accept(root);
            assertTrue(accesses.get() <= 40 * (size + 1), "Repeated UNION traversal: " + accesses.get());
        }
    }

    @Test
    public void testCollectorVisitsNestedAndWidePlansLinearly() {
        assertLinearTraversal(ConstantColumnRefCollector::collect);
    }

    @Test
    public void testScalarRewriteVisitsNestedAndWidePlansLinearly() {
        assertLinearTraversal(root -> new SimplifyScalarExpressionsRule().rewrite(root, null));
    }

    @Test
    public void testKeyRewriteVisitsNestedAndWidePlansLinearly() {
        assertLinearTraversal(root -> new EliminateConstantKeysRule().rewrite(root, null));
    }

    @Test
    public void testPartialMemoTreesAreLeftUntouched() {
        Group child = new Group(1);
        Group owner = new Group(2);
        GroupExpression groupExpression = new GroupExpression(
                new LogicalProjectOperator(Map.of(value, ConstantOperator.createInt(7))), List.of(child));
        owner.addExpression(groupExpression);
        OptExpression partial = new OptExpression(groupExpression, List.of());
        OptExpression root = OptExpression.create(new LogicalProjectOperator(Map.of(value, value)), partial);
        assertSame(root, new SimplifyScalarExpressionsRule().rewrite(root, null));
        assertSame(root, new EliminateConstantKeysRule().rewrite(root, null));
        assertSame(groupExpression, partial.getGroupExpression());
        assertTrue(ConstantColumnRefCollector.collect(root).isEmpty());
        assertTrue(ConstantColumnRefCollector.mayGenerateNulls(root));
        assertTrue(groupExpression.getOp().getRowOutputInfo(List.of()).getColumnRefMap().containsKey(value));
    }

    @Test
    public void testChangedParentDoesNotInvalidateBoundChildCaches() {
        LogicalValuesOperator values = new LogicalValuesOperator(List.of(value),
                List.of(List.of(ConstantOperator.createInt(7))));
        RowOutputInfo originalOutput = values.getRowOutputInfo(List.of());
        Group owner = new Group(1);
        GroupExpression groupExpression = new GroupExpression(values, List.of());
        owner.addExpression(groupExpression);
        OptExpression bound = new OptExpression(groupExpression, List.of());
        bound.deriveLogicalPropertyItself();
        OptExpression root = OptExpression.create(new LogicalProjectOperator(Map.of(value, value)), bound);
        OptExpression result = new SimplifyScalarExpressionsRule().rewrite(root, null);
        assertNotSame(root, result);
        assertSame(bound, result.inputAt(0));
        SimplifyScalarExpressionsRule.refreshProperties(result);
        assertSame(groupExpression, result.inputAt(0).getGroupExpression());
        assertSame(originalOutput, values.getRowOutputInfo(List.of()));
    }
}
