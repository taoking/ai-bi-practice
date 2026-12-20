package org.aibi.dataset;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.InferredColumn;

/**
 * Column name validation and old-vs-new field alignment for SQL datasets (PRD US-33, 数据模型 §3.7, openapi
 * {@code createSqlDataset} / {@code updateDatasetSql}).
 */
final class SqlFieldAlignment {

    /** Field-level error code for blank, unnamed or duplicate SQL result columns (openapi {@code FieldError.code}). */
    static final String COLUMN_NAME_INVALID = "COLUMN_NAME_INVALID";
    /** PostgreSQL's default label for an unnamed expression such as {@code SELECT 1 + 1}. */
    static final String PG_UNNAMED_COLUMN = "?column?";
    /** {@code dataset_field.column_name} is {@code varchar(255)}. */
    static final int MAX_COLUMN_NAME = 255;

    private SqlFieldAlignment() {
    }

    /**
     * Validates inferred columns before saving a SQL dataset:
     * <ul>
     *   <li>at least one column;</li>
     *   <li>every column name is non-blank, not PG's {@code ?column?}, has no NUL, and fits in 255 chars;</li>
     *   <li>no duplicate column names (case-sensitive on PG, case-insensitive on MySQL and MariaDB).</li>
     * </ul>
     *
     * @throws ValidationFailedException 400 {@code VALIDATION_FAILED} with {@code field = "sql"},
     *                                   {@code code = "COLUMN_NAME_INVALID"}
     */
    static void validateColumns(List<InferredColumn> columns, DatabaseKind kind) {
        if (columns.isEmpty()) {
            throw columnNameInvalid("查询未返回任何列");
        }
        Set<String> seen = new HashSet<>();
        for (InferredColumn col : columns) {
            String name = col.columnName();
            if (name == null || name.isBlank() || (kind == DatabaseKind.POSTGRESQL && PG_UNNAMED_COLUMN.equals(name))) {
                throw columnNameInvalid("第 " + col.ordinal() + " 列缺少有效列名，请使用 AS 为列添加别名");
            }
            if (name.indexOf('\0') >= 0) {
                throw columnNameInvalid("第 " + col.ordinal() + " 列列名包含非法字符，请使用 AS 为列添加别名");
            }
            if (name.codePointCount(0, name.length()) > MAX_COLUMN_NAME) {
                throw columnNameInvalid("列「" + name.substring(0, 32) + "…」名称超过 255 个字符，请使用 AS 指定较短别名");
            }
            String key = switch (kind) {
                case POSTGRESQL -> name;
                case MYSQL, MARIADB -> name.toLowerCase(Locale.ROOT);
            };
            if (!seen.add(key)) {
                throw columnNameInvalid("查询结果存在重复的列名「" + name + "」，请使用 AS 为列添加唯一别名");
            }
        }
    }

    static ValidationFailedException columnNameInvalid(String message) {
        return new ValidationFailedException(List.of(new FieldErrorItem("sql", COLUMN_NAME_INVALID, message)));
    }

    /**
     * Aligns {@code existing} fields against {@code inferred} columns by {@code columnName} (数据模型 §3.7):
     * <ul>
     *   <li>retained columns keep their {@code id} and user settings, updating ordinal/types and resetting
     *       {@code role}/{@code defaultAggregation} only if incompatible with the new type;</li>
     *   <li>new columns receive US-30 defaults;</li>
     *   <li>disappeared columns are returned in {@code removed} (in their previous order) for reference checking.</li>
     * </ul>
     */
    static Plan align(List<DatasetField> existing, List<InferredColumn> inferred) {
        Map<String, DatasetField> byName = new LinkedHashMap<>();
        for (DatasetField f : existing) {
            byName.put(f.columnName(), f);
        }
        List<DatasetField> retained = new ArrayList<>();
        List<DatasetField> added = new ArrayList<>();
        Set<String> keptNames = new HashSet<>();

        for (InferredColumn col : inferred) {
            DatasetField prev = byName.get(col.columnName());
            if (prev != null) {
                retained.add(prev.withInferredSchema(col.ordinal(), col.dbType(), col.dataType(), col.tzAware()));
                keptNames.add(col.columnName());
            } else {
                added.add(DatasetField.fromColumn(col.columnName(), col.ordinal(), col.dbType(), col.dataType(),
                        col.tzAware()));
            }
        }

        List<DatasetField> removed = existing.stream()
                .filter(f -> !keptNames.contains(f.columnName()))
                .toList();

        return new Plan(retained, added, removed);
    }

    record Plan(List<DatasetField> retained, List<DatasetField> added, List<DatasetField> removed) {

        Plan {
            retained = List.copyOf(retained);
            added = List.copyOf(added);
            removed = List.copyOf(removed);
        }
    }
}
