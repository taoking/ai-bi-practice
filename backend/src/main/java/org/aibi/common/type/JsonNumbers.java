package org.aibi.common.type;

import java.math.BigDecimal;

import tools.jackson.core.StreamReadConstraints;
import tools.jackson.databind.JsonNode;

public final class JsonNumbers {

    private JsonNumbers() {
    }

    /** PostgreSQL jsonb expands exponents. Bound digits without allocating the expanded string. */
    public static boolean fitsJsonb(JsonNode node) {
        if (node == null || !node.isNumber()) {
            return false;
        }
        // DecimalNode.doubleValue() throws for overflow. Number.doubleValue() returns infinity.
        if (node.isFloatingPointNumber() && !Double.isFinite(node.numberValue().doubleValue())) {
            return false;
        }
        BigDecimal value = node.decimalValue();
        long scale = value.scale();
        long integerDigits = Math.max(0L, value.precision() - scale);
        long fractionDigits = Math.max(0L, scale);
        // Jackson's 1000-digit limit is stricter than PostgreSQL numeric in both directions.
        return integerDigits + fractionDigits <= StreamReadConstraints.DEFAULT_MAX_NUM_LEN;
    }
}
