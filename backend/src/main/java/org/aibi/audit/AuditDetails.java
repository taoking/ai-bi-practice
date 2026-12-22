package org.aibi.audit;

import java.util.Map;

import org.aibi.common.persistence.JsonbValue;

import com.fasterxml.jackson.annotation.JsonValue;

/** Column {@code audit_log.details} (数据模型 §5.5), written through the shared {@code JsonbConverters}. */
record AuditDetails(@JsonValue Map<String, Object> values) implements JsonbValue {

    /** Conversion errors print the value; the details must not end up in a log that way (架构 §2.10). */
    @Override
    public String toString() {
        return "AuditDetails[***]";
    }
}
