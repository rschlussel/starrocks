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

package com.starrocks.sql.plan;

import com.starrocks.catalog.AggregateFunction;
import com.starrocks.sql.ast.expression.AnalyticWindow;
import com.starrocks.sql.optimizer.Utils;
import com.starrocks.sql.optimizer.operator.physical.PhysicalHashAggregateOperator;
import com.starrocks.sql.optimizer.operator.physical.PhysicalWindowOperator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LateConstantOptimizationTest extends PlanTestBase {
    @BeforeAll
    public static void beforeClass() throws Exception {
        PlanTestBase.beforeClass();
    }

    @Test
    public void testFoldedAndAliasedSortKeys() throws Exception {
        for (String sql : List.of("select v1 from t0 order by null + 1",
                "select distinct v1, concat('Cur', 'rent') period from t0 order by period",
                "select v1 from t0 order by case when v2 > 0 then 7 else 7 end")) {
            assertNotContains(getFragmentPlan(sql), ":SORT", ":TOP-N");
        }
        assertContains(getFragmentPlan("select distinct v1, 'Current' period from t0 order by period, v1 desc"),
                "order by: <slot 1> 1: v1 DESC");
    }

    @Test
    public void testConstantSortLimitAndOffset() throws Exception {
        String plan = getFragmentPlan("select v1 from t0 order by null + 1 limit 5, 10");
        assertNotContains(plan, ":TOP-N", ":SORT");
        assertContains(plan, "offset: 5", "limit: 10");
    }

    @Test
    public void testSortOrdinalsAreResolvedBeforeConstantPruning() throws Exception {
        assertContains(getFragmentPlan("select v1 from t0 order by 1"), "order by: <slot 1> 1: v1 ASC");
        assertContains(getFragmentPlan("select 7 c, v1 from t0 order by 2"), "order by: <slot 1> 1: v1 ASC");
        assertNotContains(getFragmentPlan("select 7 c, v1 from t0 order by 1"), ":SORT", ":TOP-N");
        assertNotContains(getFragmentPlan("select v1 from t0 order by cast(1 as int)"), ":SORT", ":TOP-N");
        List<PhysicalHashAggregateOperator> aggregates = new ArrayList<>();
        Utils.extractOperator(getExecPlan("select array_agg(v1 order by 1) from t0").getPhysicalPlan(), aggregates,
                op -> op instanceof PhysicalHashAggregateOperator);
        assertTrue(!aggregates.isEmpty());
        aggregates.forEach(aggregation -> aggregation.getAggregations().values().forEach(call ->
                assertEquals(List.of(true), ((AggregateFunction) call.getFunction()).getIsAscOrder())));
    }

    @Test
    public void testRuntimeCallsAreNotTreatedAsEvaluatedConstants() throws Exception {
        for (String function : List.of("sleep(1)", "rand()")) {
            assertContains(getFragmentPlan("select v1 from t0 order by " + function), ":SORT");
        }
    }

    @Test
    public void testFoldedAggregateOrderFieldsAreRemovedBeforeSplitting() throws Exception {
        for (String expression : List.of("array_agg(v1 order by case when v2 > 0 then 7 else 7 end)",
                "group_concat(v1 order by case when v2 > 0 then 7 else 7 end separator '|')")) {
            List<PhysicalHashAggregateOperator> aggregates = new ArrayList<>();
            Utils.extractOperator(getExecPlan("select /*+set_var(new_planner_agg_stage=2) */ " + expression + " from t0")
                    .getPhysicalPlan(), aggregates, op -> op instanceof PhysicalHashAggregateOperator);
            assertTrue(!aggregates.isEmpty());
            for (PhysicalHashAggregateOperator aggregation : aggregates) {
                aggregation.getAggregations().values().forEach(call -> {
                    AggregateFunction function = (AggregateFunction) call.getFunction();
                    assertEquals(List.of(), function.getIsAscOrder());
                    assertEquals(expression.startsWith("array") ? 1 : 2, function.getArgs().length);
                });
            }
        }
    }

    @Test
    public void testLiteralAndFoldedWindowKeysPreservePeerFrames() throws Exception {
        for (String clause : List.of("partition by 'all'", "order by 1",
                "order by case when v2 > 0 then 1 else 1 end")) {
            List<PhysicalWindowOperator> windows = new ArrayList<>();
            Utils.extractOperator(getExecPlan("select sum(v1) over(" + clause + ") from t0").getPhysicalPlan(),
                    windows, op -> op instanceof PhysicalWindowOperator);
            assertTrue(!windows.isEmpty());
            windows.forEach(window -> {
                assertEquals(List.of(), window.getPartitionExpressions());
                assertEquals(List.of(), window.getOrderByElements());
                assertEquals(List.of(), window.getEnforceOrderBy());
                if (clause.startsWith("order")) {
                    assertEquals(AnalyticWindow.Type.ROWS, window.getAnalyticWindow().getType());
                    assertEquals("UNBOUNDED FOLLOWING",
                            window.getAnalyticWindow().getRightBoundary().getBoundaryType().toString());
                }
            });
        }
    }

    @Test
    public void testWindowRangeOffsetsRetainOrderColumnWithoutSort() throws Exception {
        String sql = "select sum(v1) over(order by 1 range between 1 following and 2 following) from t0";
        List<PhysicalWindowOperator> windows = new ArrayList<>();
        Utils.extractOperator(getExecPlan(sql).getPhysicalPlan(), windows, op -> op instanceof PhysicalWindowOperator);
        assertTrue(!windows.isEmpty());
        windows.forEach(window -> {
            assertEquals(AnalyticWindow.Type.RANGE, window.getAnalyticWindow().getType());
            assertEquals(1, window.getOrderByElements().size());
            assertEquals(List.of(), window.getEnforceOrderBy());
        });
        assertNotContains(getFragmentPlan(sql), ":SORT");
    }

    @Test
    public void testCoalesceConstantsAndOuterJoinNullability() throws Exception {
        assertNotContains(getFragmentPlan("select coalesce(7, v1), coalesce(v1, 7, v2) from t0"), "coalesce(7");
        assertNotContains(getFragmentPlan("select coalesce(v1, v2), ifnull(v1, v2) from t0_not_null"),
                "coalesce(", "ifnull(");
        String plan = getFragmentPlan("select coalesce(b.v1, 7) from t0 a left join t0_not_null b on a.v1=b.v1");
        assertContains(plan, "coalesce(");
    }

    @Test
    public void testUnionWithDifferentNullabilityKeepsFallbacks() throws Exception {
        for (String filter : List.of("", " where v1 is not null")) {
            String sql = "select coalesce(x, 7), ifnull(x, 7) from " +
                    "(select v1 x from t0_not_null union all select v1 from t0" + filter + ") u";
            assertContains(getFragmentPlan(sql), "coalesce(", "ifnull(");
        }
    }

    @Test
    public void testRankingFunctionsUseFullPeerGroupForFoldedOrder() throws Exception {
        for (String name : List.of("rank", "dense_rank", "cume_dist", "percent_rank")) {
            for (String clause : List.of("order by 1", "partition by v2 order by concat('con', 'stant')",
                    "order by case when v2 > 0 then 7 else 7 end")) {
                List<PhysicalWindowOperator> windows = new ArrayList<>();
                Utils.extractOperator(getExecPlan("select " + name + "() over(" + clause + ") from t0")
                        .getPhysicalPlan(), windows, op -> op instanceof PhysicalWindowOperator);
                assertTrue(!windows.isEmpty());
                windows.forEach(window -> {
                    assertEquals(List.of(), window.getOrderByElements());
                    assertEquals(AnalyticWindow.Type.ROWS, window.getAnalyticWindow().getType());
                    assertEquals("UNBOUNDED FOLLOWING",
                            window.getAnalyticWindow().getRightBoundary().getBoundaryType().toString());
                });
            }
        }
    }
}
