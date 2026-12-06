package org.aibi.query.result;

import java.util.List;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * The JSON form of {@link FieldValues#values()} (openapi.yaml {@code ScalarValue}, PRD US-24, US-35), delegating each
 * scalar to {@link RowsSerializer#writeCell} so dates, date-times and plain decimals match {@link QueryResult}
 * independently of Jackson's global settings. Null elements are rejected because field values are non-null.
 */
public final class ScalarValuesSerializer extends StdSerializer<List<Object>> {

    @SuppressWarnings({"unchecked", "rawtypes"})
    public ScalarValuesSerializer() {
        super((Class) List.class);
    }

    @Override
    public void serialize(List<Object> values, JsonGenerator gen, SerializationContext ctxt) {
        gen.writeStartArray();
        for (Object value : values) {
            if (value == null) {
                throw new IllegalStateException("FieldValues must not contain null");
            }
            RowsSerializer.writeCell(value, gen);
        }
        gen.writeEndArray();
    }
}
