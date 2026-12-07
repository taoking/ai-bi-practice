package org.aibi.query.result;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import tools.jackson.databind.annotation.JsonSerialize;

/**
 * Distinct non-null values of a dataset field in ascending order, mirrors {@code FieldValues} in openapi.yaml (PRD
 * US-35).
 *
 * @param values    non-null scalar Java values ({@code String}, {@code Long}, {@code BigInteger}, {@code BigDecimal},
 *                  {@code Boolean}, {@code LocalDate}, {@code LocalDateTime}); serialized via
 *                  {@link ScalarValuesSerializer}
 * @param truncated {@code true} when more distinct values matched than {@code BI_FIELD_VALUES_LIMIT}
 */
@JsonPropertyOrder({"values", "truncated"})
public record FieldValues(
        @JsonSerialize(using = ScalarValuesSerializer.class) List<Object> values,
        boolean truncated) {

    public FieldValues {
        // List.copyOf also rejects null elements, enforcing openapi ScalarValue (non-null).
        values = List.copyOf(values);
    }
}
