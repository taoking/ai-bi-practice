package org.aibi.query.result;

import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * Description of one result column, mirrors {@code ResultColumn} in openapi.yaml.
 *
 * @param key         {@code d0}, {@code s0}, {@code m0}, {@code c0}...: kind prefix plus position within the kind
 * @param fieldId     the dataset field; {@code null} for table preview, SQL dry run and queries built directly
 *                    from the IR
 * @param label       column header: the field's display name, or the column name when there is no field
 * @param aggregation set for measures only
 * @param timeGrain   set for dimensions with a time grain only
 */
public record ResultColumn(String key, ColumnKind kind, Long fieldId, String label, DataType dataType,
        Aggregation aggregation, TimeGrain timeGrain) {

    public ResultColumn {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(dataType, "dataType");
    }
}
