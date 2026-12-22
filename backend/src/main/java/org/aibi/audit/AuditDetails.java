package org.aibi.audit;

import java.util.Map;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Column {@code audit_log.details} (数据模型 §5.5), written and read through the shared {@code JsonbConverters}. */
record AuditDetails(@JsonValue Map<String, Object> values) implements JsonbValue {

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static AuditDetails of(Map<String, Object> values) {
        return new AuditDetails(values);
    }

    /** Conversion errors print the value; the details must not end up in a log that way (架构 §2.10). */
    @Override
    public String toString() {
        return "AuditDetails[***]";
    }
}
