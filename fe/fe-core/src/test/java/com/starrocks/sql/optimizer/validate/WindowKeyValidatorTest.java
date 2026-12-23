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
import com.starrocks.sql.ast.expression.AnalyticWindowBoundary;
import com.starrocks.sql.ast.expression.IntLiteral;
import com.starrocks.sql.ast.expression.SlotRef;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class WindowKeyValidatorTest {
    @Test
    public void testRejectUnnormalizedLiteralPartition() {
        assertThrows(SemanticException.class, () -> WindowKeyValidator.validate(List.of(new IntLiteral(7)), List.of(), null));
    }

    @Test
    public void testOffsetRangeRequiresAMaterializedOrderColumn() {
        AnalyticWindow frame = new AnalyticWindow(AnalyticWindow.Type.RANGE,
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.PRECEDING, new IntLiteral(1)),
                new AnalyticWindowBoundary(AnalyticWindowBoundary.BoundaryType.CURRENT_ROW, null));
        assertThrows(SemanticException.class, () -> WindowKeyValidator.validate(List.of(), List.of(), frame));
        assertThrows(SemanticException.class, () -> WindowKeyValidator.validate(List.of(),
                List.of(new OrderByElement(new IntLiteral(7), true, true)), frame));
        assertDoesNotThrow(() -> WindowKeyValidator.validate(List.of(),
                List.of(new OrderByElement(new SlotRef(null, "order_column"), true, true)), frame));
    }
}
