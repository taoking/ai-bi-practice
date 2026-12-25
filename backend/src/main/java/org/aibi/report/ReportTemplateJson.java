package org.aibi.report;

import java.util.Comparator;
import java.util.Objects;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import tools.jackson.databind.JsonNode;

/** Column {@code report.template} (数据模型 §3.15): the normalized template, through the shared {@code JsonbConverters}. */
record ReportTemplateJson(@JsonValue JsonNode value) implements JsonbValue {

    /** Leaf comparison for {@link JsonNode#equals(Comparator, JsonNode)}; only equal or not equal, no ordering. */
    private static final Comparator<JsonNode> NUMBERS_BY_VALUE = (a, b) -> {
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue());
        }
        return a.equals(b) ? 0 : 1;
    };

    ReportTemplateJson {
        Objects.requireNonNull(value, "value");
        if (!value.isObject()) {
            throw new IllegalArgumentException("report template must be a JSON object");
        }
    }

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static ReportTemplateJson of(JsonNode value) {
        return new ReportTemplateJson(value);
    }

    /** Whether both hold the same JSON, whatever the key order and the number representation (IDs: int or long node). */
    boolean hasSameContentAs(ReportTemplateJson other) {
        return value.equals(NUMBERS_BY_VALUE, other.value);
    }

    /** Works for every stored template, also one the parser of a later version would refuse. */
    int cellCount() {
        return value.path("cells").size();
    }

    /** Leaves the template out: filter values must not reach a log or an exception message (架构 §2.10). */
    @Override
    public String toString() {
        return "ReportTemplateJson[***]";
    }
}
