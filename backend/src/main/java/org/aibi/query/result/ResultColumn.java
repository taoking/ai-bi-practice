package org.aibi.query.result;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.aibi.common.type.DataType;

/**
 * Description of one result column, mirrors {@code ResultColumn} in openapi.yaml. The contract allows {@code null} only
 * for {@code fieldId}, which is always written; {@code aggregation} and {@code timeGrain} are left out of the JSON when
 * {@code null}.
 *
 * @param key         {@code d0}, {@code s0}, {@code m0}, {@code c0}...: kind prefix plus position within the kind
 * @param fieldId     the dataset field; {@code null} for table preview, SQL dry run and queries built directly
 *                    from the IR
 * @param label       column header: the field's display name, or the column name when there is no field
 * @param aggregation set for measures only
 * @param timeGrain   set for dimensions with a time grain only
 */
public record ResultColumn(String key, ColumnKind kind, Long fieldId, String label, DataType dataType,
        @JsonInclude(JsonInclude.Include.NON_NULL) Aggregation aggregation,
        @JsonInclude(JsonInclude.Include.NON_NULL) TimeGrain timeGrain) {

    public ResultColumn {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(dataType, "dataType");
    }
}
