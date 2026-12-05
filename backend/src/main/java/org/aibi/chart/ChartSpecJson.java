package org.aibi.chart;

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
}
