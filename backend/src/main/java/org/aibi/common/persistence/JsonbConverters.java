package org.aibi.common.persistence;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;

import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.data.convert.ReadingConverter;
import org.springframework.data.convert.WritingConverter;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The shared pair of {@code jsonb} converters (ADR-005 rule 7): any {@link JsonbValue} ↔ {@link PGobject} of type
 * {@code jsonb}, through Jackson. Registered once in {@link JdbcConversionsConfig}.
 */
public final class JsonbConverters {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private JsonbConverters() {
    }

    /** Both converters, for {@code JdbcCustomConversions}. */
    public static List<GenericConverter> all() {
        return List.of(new Writing(), new Reading());
    }

    @WritingConverter
    static final class Writing implements GenericConverter {

        @Override
        public Set<ConvertiblePair> getConvertibleTypes() {
            return Set.of(new ConvertiblePair(JsonbValue.class, PGobject.class));
        }

        @Override
        public Object convert(Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
            if (source == null) {
                return null;
            }
            PGobject json = new PGobject();
            json.setType("jsonb");
            try {
                json.setValue(JSON.writeValueAsString(source));
            } catch (SQLException e) {
                throw new IllegalStateException("cannot build a jsonb value", e);
            }
            return json;
        }
    }

    @ReadingConverter
    static final class Reading implements GenericConverter {

        @Override
        public Set<ConvertiblePair> getConvertibleTypes() {
            return Set.of(new ConvertiblePair(PGobject.class, JsonbValue.class));
        }

        @Override
        public Object convert(Object source, TypeDescriptor sourceType, TypeDescriptor targetType) {
            if (source == null) {
                return null;
            }
            String value = ((PGobject) source).getValue();
            return value == null ? null : JSON.readValue(value, targetType.getType());
        }
    }
}
