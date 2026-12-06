package org.aibi.dataset;

import java.util.Objects;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.FieldRole;

/**
 * A row of {@code dataset_field} (数据模型 §3.7). {@code id} is the field's stable identifier, the {@code fieldId} of
 * chart specs. {@code columnName}, {@code dbType}, {@code dataType} and {@code tzAware} come from metadata and never
 * change by user edits (US-31).
 *
 * @param id                 {@code null} before insert
 * @param defaultAggregation {@code null} for dimensions
 */
record DatasetField(
        Long id,
        long datasetId,
        String columnName,
        int ordinal,
        String dbType,
        DataType dataType,
        boolean tzAware,
        String displayName,
        FieldRole role,
        Aggregation defaultAggregation,
        boolean hidden,
        String description) {

    /** Display names are at most this many characters (数据模型 §3.7, openapi {@code Name}). */
    static final int MAX_DISPLAY_NAME = 64;

    DatasetField {
        Objects.requireNonNull(columnName, "columnName");
        Objects.requireNonNull(dataType, "dataType");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(role, "role");
    }

    /**
     * The defaults of US-30 for a column of a new dataset: display name = column name (cut to 64 characters);
     * {@code INTEGER} and {@code DECIMAL} are measures summed by default, everything else is a dimension;
     * {@code UNKNOWN} is hidden.
     */
    static DatasetField fromColumn(String columnName, int ordinal, String dbType, DataType dataType, boolean tzAware) {
        boolean measure = dataType.isNumeric();
        return new DatasetField(null, 0, columnName, ordinal, dbType, dataType, tzAware,
                defaultDisplayName(columnName, ordinal), measure ? FieldRole.MEASURE : FieldRole.DIMENSION,
                measure ? Aggregation.SUM : null, dataType == DataType.UNKNOWN, null);
    }

    /** The user-editable part replaced (US-31); the column, its types and the ordinal stay. */
    DatasetField withSettings(String newDisplayName, FieldRole newRole, Aggregation newAggregation, boolean newHidden,
            String newDescription) {
        return new DatasetField(id, datasetId, columnName, ordinal, dbType, dataType, tzAware, newDisplayName, newRole,
                newAggregation, newHidden, newDescription);
    }

    /**
     * Schema updated when a SQL dataset's SQL changes (数据模型 §3.7, US-33): updates ordinal and database/system types
     * while keeping {@code id}, {@code displayName}, {@code hidden}, and {@code description}. If the previous
     * {@code role} / {@code defaultAggregation} is no longer compatible with {@code newDataType}, resets both to
     * {@code newDataType}'s US-30 defaults.
     */
    DatasetField withInferredSchema(int newOrdinal, String newDbType, DataType newDataType, boolean newTzAware) {
        FieldRole nextRole = role;
        Aggregation nextAggregation = defaultAggregation;
        if (!isRoleCompatible(role, defaultAggregation, newDataType)) {
            boolean measure = newDataType.isNumeric();
            nextRole = measure ? FieldRole.MEASURE : FieldRole.DIMENSION;
            nextAggregation = measure ? Aggregation.SUM : null;
        }
        return new DatasetField(id, datasetId, columnName, newOrdinal, newDbType, newDataType, newTzAware,
                displayName, nextRole, nextAggregation, hidden, description);
    }

    static boolean isRoleCompatible(FieldRole role, Aggregation aggregation, DataType dataType) {
        if (role == FieldRole.DIMENSION) {
            return aggregation == null;
        }
        return dataType != DataType.UNKNOWN && aggregation != null && aggregation.accepts(dataType);
    }

    /**
     * The column name cut to {@value #MAX_DISPLAY_NAME} code points. A name of white space only (PG allows a quoted
     * {@code " "}) would break {@code ck_dataset_field_display_name}, so it becomes "字段 n".
     */
    static String defaultDisplayName(String columnName, int ordinal) {
        String name = columnName.codePointCount(0, columnName.length()) > MAX_DISPLAY_NAME
                ? columnName.substring(0, columnName.offsetByCodePoints(0, MAX_DISPLAY_NAME))
                : columnName;
        return name.isBlank() ? "字段 " + ordinal : name;
    }
}
