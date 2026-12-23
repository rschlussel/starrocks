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

package com.starrocks.sql.optimizer.rewrite.scalar;

import com.starrocks.sql.optimizer.operator.scalar.CallOperator;
import com.starrocks.sql.optimizer.operator.scalar.ColumnRefOperator;
import com.starrocks.sql.optimizer.operator.scalar.ConstantOperator;
import com.starrocks.sql.optimizer.operator.scalar.ScalarOperator;
import com.starrocks.sql.optimizer.rewrite.ScalarOperatorRewriter;
import com.starrocks.type.IntegerType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;

public class CoalesceSimplificationTest {
    private final ColumnRefOperator nullable = new ColumnRefOperator(1, IntegerType.INT, "nullable", true);
    private final ColumnRefOperator notNull = new ColumnRefOperator(2, IntegerType.INT, "not_null", false);
    private final ConstantOperator seven = ConstantOperator.createInt(7);
    private final ConstantOperator nullValue = ConstantOperator.createNull(IntegerType.INT);

    private ScalarOperator simplify(CallOperator call, boolean useNullability) {
        return new ScalarOperatorRewriter().rewrite(call, List.of(new SimplifiedPredicateRule(useNullability)));
    }

    @Test
    public void testFirstNonNullArgumentAndNullArguments() {
        assertEquals(seven, simplify(new CallOperator("coalesce", IntegerType.INT, List.of(seven, nullable)), true));
        assertEquals(notNull, simplify(new CallOperator("coalesce", IntegerType.INT, List.of(notNull, nullable)), true));
        assertEquals(nullable, simplify(new CallOperator("coalesce", IntegerType.INT, List.of(nullValue, nullable)), true));
        assertEquals(nullValue, simplify(new CallOperator("coalesce", IntegerType.INT, List.of(nullValue, nullValue)), true));
    }

    @Test
    public void testTruncateAfterNonNullArgumentWithoutMutatingOriginal() {
        CallOperator call = new CallOperator("coalesce", IntegerType.INT, List.of(nullable, seven, notNull));
        CallOperator result = assertInstanceOf(CallOperator.class, simplify(call, true));
        assertEquals(List.of(nullable, seven), result.getChildren());
        assertEquals(List.of(nullable, seven, notNull), call.getChildren());
        CallOperator byColumn = new CallOperator("coalesce", IntegerType.INT, List.of(nullable, notNull, seven));
        assertEquals(List.of(nullable, notNull), ((CallOperator) simplify(byColumn, true)).getChildren());
    }

    @Test
    public void testUnsafeColumnNullabilityDoesNotRemoveFallback() {
        CallOperator call = new CallOperator("coalesce", IntegerType.INT, List.of(notNull, seven));
        assertSame(call, simplify(call, false));
        assertEquals(seven, simplify(new CallOperator("coalesce", IntegerType.INT, List.of(seven, nullable)), false));
        CallOperator ifNull = new CallOperator("ifnull", IntegerType.INT, List.of(notNull, seven));
        assertSame(ifNull, simplify(ifNull, false));
        assertEquals(notNull, simplify(ifNull, true));
    }

    @Test
    public void testFilterOnlyReductionRemainsContextual() {
        ColumnRefOperator flag = new ColumnRefOperator(3, com.starrocks.type.BooleanType.BOOLEAN, "flag", true);
        CallOperator call = new CallOperator("coalesce", com.starrocks.type.BooleanType.BOOLEAN,
                List.of(flag, ConstantOperator.FALSE));
        assertSame(call, simplify(call, true));
        assertEquals(flag, SimplifiedPredicateRule.simplifiedCoalesce(call, true));
    }
}
