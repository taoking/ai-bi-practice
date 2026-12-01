package org.aibi.common.persistence;

/**
 * Marks a value type that an aggregate stores in a {@code jsonb} column (ADR-005 rule 7, 数据模型 §2 item 10).
 * The shared converters of {@link JsonbConverters} write it with Jackson and read it back into the declared
 * property type, so modules do not write their own converters. Implementations must be (de)serializable by a
 * default Jackson mapper, e.g. a record wrapping a list with {@code @JsonValue} and a delegating
 * {@code @JsonCreator}.
 */
public interface JsonbValue {
}
