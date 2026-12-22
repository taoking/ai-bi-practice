package org.aibi.chart;

import java.util.Comparator;
import java.util.Objects;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import tools.jackson.databind.JsonNode;

/**
 * Column {@code chart.spec} (数据模型 §3.8, §5.1): the normalised {@code ChartSpec} JSON object, persisted through the
 * shared {@code JsonbConverters}.
 */
public record ChartSpecJson(@JsonValue JsonNode value) implements JsonbValue {

    /** Leaf comparison for {@link JsonNode#equals(Comparator, JsonNode)}; only equal or not equal, no ordering. */
    private static final Comparator<JsonNode> NUMBERS_BY_VALUE = (a, b) -> {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue());
        }
        return a.equals(b) ? 0 : 1;
    };

    public ChartSpecJson {
        Objects.requireNonNull(value, "value");
        if (!value.isObject()) {
            throw new IllegalArgumentException("chart spec must be a JSON object");
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static ChartSpecJson of(JsonNode value) {
        return new ChartSpecJson(value);
    }

    /**
     * Whether both hold the same JSON, whatever the key order and number representation. {@code equals} is stricter:
     * an ID is a long node in a spec just normalised but an int node when read back from the column.
     */
    boolean hasSameContentAs(ChartSpecJson other) {
        return value.equals(NUMBERS_BY_VALUE, other.value);
    }
}
