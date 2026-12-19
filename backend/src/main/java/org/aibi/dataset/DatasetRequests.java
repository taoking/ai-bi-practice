package org.aibi.dataset;

import java.util.List;

import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.FieldRole;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * Request bodies of {@code /api/datasets} (openapi {@code TableDatasetCreateRequest}, {@code DatasetUpdateRequest},
 * {@code DatasetFieldUpdate}). Unknown and read-only fields ({@code id}, {@code ownerId}, {@code kind},
 * {@code columnName}, {@code dataType}, ...) are ignored by Jackson (PRD §2.8, US-31).
 */
final class DatasetRequests {

    static final String NAME_MESSAGE = "名称去掉首尾空白后须为 1～64 个字符";
    static final String DESCRIPTION_MESSAGE = "描述不能超过 500 个字符";
    /** openapi {@code TableDatasetCreateRequest.schema} / {@code table}: 1..255. */
    static final int MAX_SOURCE_NAME = 255;
    /** openapi {@code SqlText}: 1..20000 (ADR-006 §4.1). */
    static final int MAX_SQL_LENGTH = 20_000;
    static final String SQL_LENGTH_MESSAGE = "SQL 长度须为 1～20000 个字符";
    /** PostgreSQL cannot store NUL in text; names reject it through {@code TrimmedLength}. */
    static final String NO_NUL = "[^\\x00]*";
    static final String NUL_MESSAGE = "不能包含 NUL 字符";

    private DatasetRequests() {
    }

    /** openapi {@code TableDatasetCreateRequest}: {@code schema} and {@code table} match the metadata exactly. */
    record CreateTable(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = "请选择数据源") @Positive(message = "必须是正整数") Long datasourceId,
            @NotNull(message = "请选择 schema")
            @CodePointLength(min = 1, max = MAX_SOURCE_NAME, message = "长度须为 1～255 个字符") String schema,
            @NotNull(message = "请选择表")
            @CodePointLength(min = 1, max = MAX_SOURCE_NAME, message = "长度须为 1～255 个字符") String table) {
    }

    /**
     * openapi {@code DatasetUpdateRequest}: PUT replaces name and description ({@code null} clears it);
     * {@code fields} left out keeps the fields, given it must list every field once.
     */
    record Update(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            List<@NotNull(message = "字段不能为空") @Valid FieldUpdate> fields,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    /**
     * openapi {@code DatasetFieldUpdate}. Whether role and aggregation fit the field's type is checked by the service,
     * which knows the type.
     */
    record FieldUpdate(
            @NotNull(message = "缺少字段 ID") @Positive(message = "必须是正整数") Long id,
            @NotNull(message = "请输入显示名") @TrimmedLength(max = 64, message = "显示名去掉首尾空白后须为 1～64 个字符")
            String displayName,
            @NotNull(message = "请选择角色") FieldRole role,
            Aggregation defaultAggregation,
            @NotNull(message = "请选择是否隐藏") Boolean hidden,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description) {
    }

    /** openapi {@code SqlDatasetCreateRequest}: ADMIN only (US-33). */
    record CreateSql(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = "请选择数据源") @Positive(message = "必须是正整数") Long datasourceId,
            @NotNull(message = "请输入 SQL")
            @CodePointLength(min = 1, max = MAX_SQL_LENGTH, message = SQL_LENGTH_MESSAGE) String sql) {

        @Override
        public String toString() {
            return "DatasetRequests.CreateSql[name=" + name + ", description=" + description
                    + ", datasourceId=" + datasourceId
                    + ", sqlLength=" + (sql == null ? "null" : sql.length()) + "]";
        }
    }

    /** openapi {@code SqlDryRunRequest}: ADMIN only (US-33, US-34). */
    record SqlDryRun(
            @NotNull(message = "请选择数据源") @Positive(message = "必须是正整数") Long datasourceId,
            @NotNull(message = "请输入 SQL")
            @CodePointLength(min = 1, max = MAX_SQL_LENGTH, message = SQL_LENGTH_MESSAGE) String sql) {

        @Override
        public String toString() {
            return "DatasetRequests.SqlDryRun[datasourceId=" + datasourceId
                    + ", sqlLength=" + (sql == null ? "null" : sql.length()) + "]";
        }
    }

    /** openapi {@code SqlUpdateRequest}: ADMIN only, versioned (US-33). */
    record UpdateSql(
            @NotNull(message = "请输入 SQL")
            @CodePointLength(min = 1, max = MAX_SQL_LENGTH, message = SQL_LENGTH_MESSAGE) String sql,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {

        @Override
        public String toString() {
            return "DatasetRequests.UpdateSql[sqlLength=" + (sql == null ? "null" : sql.length())
                    + ", version=" + version + "]";
        }
    }
}
