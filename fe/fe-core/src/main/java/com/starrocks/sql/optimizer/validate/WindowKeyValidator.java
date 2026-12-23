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

package com.starrocks.sql.optimizer.validate;

import com.starrocks.sql.analyzer.SemanticException;
import com.starrocks.sql.ast.OrderByElement;
import com.starrocks.sql.ast.expression.AnalyticWindow;
import com.starrocks.sql.ast.expression.Expr;
import com.starrocks.sql.optimizer.rule.tree.NormalizeConstantWindowKeysRule;

import java.util.List;

/** Mandatory execution checks for the expressions actually serialized to the analytic executor. */
public final class WindowKeyValidator {
    private WindowKeyValidator() {
    }

    public static void validate(List<Expr> partitions, List<OrderByElement> order, AnalyticWindow frame) {
        if (partitions.stream().anyMatch(Expr::isConstant)) {
            throw new SemanticException("Constant PARTITION BY expressions must be normalized before window execution");
        }
        if (NormalizeConstantWindowKeysRule.hasRangeOffsets(frame) &&
                (order.size() != 1 || order.stream().anyMatch(key -> key.getExpr().isConstant()))) {
            // Analytor's offset cursor needs an expanded order column, not a literal ConstColumn.
            throw new SemanticException("Constant ORDER BY expressions are not supported for RANGE windows with offsets");
        }
    }
}
