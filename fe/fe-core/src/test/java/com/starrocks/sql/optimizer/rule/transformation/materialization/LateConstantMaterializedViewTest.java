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

package com.starrocks.sql.optimizer.rule.transformation.materialization;

import com.starrocks.common.Config;
import com.starrocks.common.FeConstants;
import com.starrocks.pseudocluster.PseudoCluster;
import com.starrocks.qe.SessionVariable;
import com.starrocks.sql.optimizer.CachingMvPlanContextBuilder;
import com.starrocks.sql.plan.PlanTestBase;
import com.starrocks.utframe.UtFrameUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class LateConstantMaterializedViewTest extends MVTestBase {
    private static final String FROM = " FROM late_constant_a a JOIN late_constant_b b ON a.id=b.id";
    private static final String CONDITIONAL = "IF(a.id<=>b.id,7,a.payload)";

    @BeforeAll
    public static void beforeClass() throws Exception {
        FeConstants.runningUnitTest = true;
        Config.enable_virtual_columns = false;
        CachingMvPlanContextBuilder.getInstance().rebuildCache();
        // PseudoCluster requires an absolute run directory; use JUnit's directory for reliable cleanup.
        PseudoCluster.getOrCreate(temp.toPath().resolve("cluster").toString(), true, UtFrameUtils.findValidPort(), 1);
        MVTestBase.beforeClass();
        starRocksAssert.withTable("CREATE TABLE late_constant_a(id INT NOT NULL, payload INT) DUPLICATE KEY(id) " +
                "DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
        starRocksAssert.withTable("CREATE TABLE late_constant_b(id INT NOT NULL) DUPLICATE KEY(id) " +
                "DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES('replication_num'='1')");
        cluster.runSql("test", "INSERT INTO late_constant_a VALUES (1,10),(2,20)");
        cluster.runSql("test", "INSERT INTO late_constant_b VALUES (1),(2)");
        createAndRefreshMv("CREATE MATERIALIZED VIEW late_constant_mv DISTRIBUTED BY HASH(id) BUCKETS 1 REFRESH MANUAL " +
                "AS SELECT a.id,a.payload FROM late_constant_a a JOIN late_constant_b b ON a.id=b.id");
    }

    @Test
    public void testMemoSubstitutionSimplifiesScalarsAndParentKeys() throws Exception {
        SessionVariable previous = connectContext.getSessionVariable().clone();
        try {
            SessionVariable session = connectContext.getSessionVariable();
            session.setEnableForceRuleBasedMvRewrite(false);
            session.setEnableMaterializedViewMultiStagesRewrite(false);
            session.setEnableMaterializedViewViewDeltaRewrite(true);
            session.setEnableMaterializedViewSingleTableViewDeltaRewrite(true);
            String query = "SELECT " + CONDITIONAL + " k" + FROM;
            session.setEnableMaterializedViewRewrite(false);
            PlanTestBase.assertContains(getFragmentPlan(query + " ORDER BY k"), "if(", ":SORT");
            session.setEnableMaterializedViewRewrite(true);

            String plan = getFragmentPlan(query + " ORDER BY k");
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", ":SORT", ":TOP-N");

            plan = getFragmentPlan(query + " ORDER BY k LIMIT 1 OFFSET 1");
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", ":SORT", ":TOP-N");
            PlanTestBase.assertContains(plan, "offset: 1", "limit: 1");

            plan = getFragmentPlan("SELECT " + CONDITIONAL + " k,a.id" + FROM + " ORDER BY k,a.id DESC");
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", "if ASC");
            PlanTestBase.assertContains(plan, "order by:", "id DESC");

            plan = getFragmentPlan("SELECT DISTINCT " + CONDITIONAL + " k" + FROM);
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", ":AGGREGATE");
            PlanTestBase.assertContains(plan, "limit: 1");

            plan = getFragmentPlan("SELECT DISTINCT " + CONDITIONAL + " k" + FROM + " ORDER BY k");
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", ":AGGREGATE", ":SORT", ":TOP-N");

            plan = getFragmentPlan("SELECT SUM(a.payload) OVER(ORDER BY " + CONDITIONAL + ")" + FROM);
            assertMv(plan);
            PlanTestBase.assertNotContains(plan, "if(", ":SORT");
            PlanTestBase.assertContains(plan, "window: ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED FOLLOWING");
        } finally {
            connectContext.setSessionVariable(previous);
        }
    }

    private void assertMv(String plan) {
        PlanTestBase.assertContains(plan, "TABLE: late_constant_mv");
    }
}
