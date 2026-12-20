package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.InferredColumn;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link SqlFieldAlignment} (PRD US-33, 数据模型 §3.7). */
class SqlFieldAlignmentTest {

    @Test
    void validatesColumnNamesForEmptyBlankPgUnnamedDuplicateAndTooLong() {
        // Valid PG columns (case-sensitive distinct names)
        SqlFieldAlignment.validateColumns(List.of(
                new InferredColumn("Region", 1, "varchar", DataType.STRING, false),
                new InferredColumn("region", 2, "varchar", DataType.STRING, false)), DatabaseKind.POSTGRESQL);

        // Empty list
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(List.of(), DatabaseKind.POSTGRESQL));
        // Blank name
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(
                List.of(new InferredColumn("   ", 1, "varchar", DataType.STRING, false)), DatabaseKind.POSTGRESQL));
        // PG ?column?
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(
                List.of(new InferredColumn("?column?", 1, "int4", DataType.INTEGER, false)), DatabaseKind.POSTGRESQL));
        // Duplicate exact name on PG
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(List.of(
                new InferredColumn("amount", 1, "numeric", DataType.DECIMAL, false),
                new InferredColumn("amount", 2, "numeric", DataType.DECIMAL, false)), DatabaseKind.POSTGRESQL));
        List<InferredColumn> mixedCase = List.of(
                new InferredColumn("Amount", 1, "DECIMAL", DataType.DECIMAL, false),
                new InferredColumn("amount", 2, "DECIMAL", DataType.DECIMAL, false));
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(mixedCase, DatabaseKind.MYSQL));
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(mixedCase, DatabaseKind.MARIADB));
        // Over 255 characters
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(
                List.of(new InferredColumn("a".repeat(256), 1, "varchar", DataType.STRING, false)),
                DatabaseKind.POSTGRESQL));
        // NUL character
        assertColumnInvalid(() -> SqlFieldAlignment.validateColumns(
                List.of(new InferredColumn("a\0b", 1, "varchar", DataType.STRING, false)),
                DatabaseKind.POSTGRESQL));
    }

    @Test
    void alignPreservesRetainedIdsAndSettingsResetsIncompatibleRolesAddsNewAndMarksRemoved() {
        DatasetField keptCompatible = new DatasetField(10L, 1L, "amount", 1, "int4", DataType.INTEGER, false,
                "金额", FieldRole.MEASURE, Aggregation.SUM, false, "总金额");
        DatasetField keptIncompatible = new DatasetField(11L, 1L, "metric_to_str", 2, "int4", DataType.INTEGER, false,
                "指标变字符", FieldRole.MEASURE, Aggregation.AVG, true, "备注");
        DatasetField keptCountOnStr = new DatasetField(12L, 1L, "id_count", 3, "int4", DataType.INTEGER, false,
                "计数", FieldRole.MEASURE, Aggregation.COUNT, false, null);
        DatasetField keptToUnknown = new DatasetField(13L, 1L, "becomes_json", 4, "int4", DataType.INTEGER, false,
                "变未知", FieldRole.MEASURE, Aggregation.COUNT, false, null);
        DatasetField keptDimBecomesNumeric = new DatasetField(14L, 1L, "code", 5, "varchar", DataType.STRING, false,
                "编码", FieldRole.DIMENSION, null, false, null);
        DatasetField disappeared = new DatasetField(15L, 1L, "dropped_col", 6, "varchar", DataType.STRING, false,
                "消失列", FieldRole.DIMENSION, null, false, null);

        List<InferredColumn> inferred = List.of(
                new InferredColumn("amount", 1, "numeric", DataType.DECIMAL, false),
                new InferredColumn("metric_to_str", 2, "text", DataType.STRING, false),
                new InferredColumn("id_count", 3, "text", DataType.STRING, false),
                new InferredColumn("becomes_json", 4, "jsonb", DataType.UNKNOWN, false),
                new InferredColumn("code", 5, "int4", DataType.INTEGER, false),
                new InferredColumn("new_qty", 6, "int8", DataType.INTEGER, false),
                new InferredColumn("new_raw", 7, "jsonb", DataType.UNKNOWN, false));

        SqlFieldAlignment.Plan plan = SqlFieldAlignment.align(
                List.of(keptCompatible, keptIncompatible, keptCountOnStr, keptToUnknown, keptDimBecomesNumeric, disappeared),
                inferred);

        assertThat(plan.retained()).hasSize(5);
        // 1. INTEGER -> DECIMAL with SUM: compatible, keeps id, displayName, role=MEASURE, SUM, description
        DatasetField f1 = plan.retained().get(0);
        assertThat(f1.id()).isEqualTo(10L);
        assertThat(f1.dataType()).isEqualTo(DataType.DECIMAL);
        assertThat(f1.dbType()).isEqualTo("numeric");
        assertThat(f1.displayName()).isEqualTo("金额");
        assertThat(f1.role()).isEqualTo(FieldRole.MEASURE);
        assertThat(f1.defaultAggregation()).isEqualTo(Aggregation.SUM);
        assertThat(f1.description()).isEqualTo("总金额");

        // 2. INTEGER (AVG) -> STRING: incompatible, resets role=DIMENSION, agg=null; keeps displayName/hidden/desc
        DatasetField f2 = plan.retained().get(1);
        assertThat(f2.id()).isEqualTo(11L);
        assertThat(f2.dataType()).isEqualTo(DataType.STRING);
        assertThat(f2.role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(f2.defaultAggregation()).isNull();
        assertThat(f2.displayName()).isEqualTo("指标变字符");
        assertThat(f2.hidden()).isTrue();
        assertThat(f2.description()).isEqualTo("备注");

        // 3. INTEGER (COUNT) -> STRING: COUNT accepts STRING -> compatible, keeps MEASURE + COUNT
        DatasetField f3 = plan.retained().get(2);
        assertThat(f3.id()).isEqualTo(12L);
        assertThat(f3.role()).isEqualTo(FieldRole.MEASURE);
        assertThat(f3.defaultAggregation()).isEqualTo(Aggregation.COUNT);

        // 4. INTEGER (COUNT) -> UNKNOWN: UNKNOWN cannot be MEASURE -> resets to DIMENSION + null
        DatasetField f4 = plan.retained().get(3);
        assertThat(f4.id()).isEqualTo(13L);
        assertThat(f4.dataType()).isEqualTo(DataType.UNKNOWN);
        assertThat(f4.role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(f4.defaultAggregation()).isNull();

        // 5. STRING (DIMENSION) -> INTEGER: DIMENSION is still compatible -> keeps DIMENSION
        DatasetField f5 = plan.retained().get(4);
        assertThat(f5.id()).isEqualTo(14L);
        assertThat(f5.dataType()).isEqualTo(DataType.INTEGER);
        assertThat(f5.role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(f5.defaultAggregation()).isNull();

        // Added columns get US-30 defaults
        assertThat(plan.added()).hasSize(2);
        assertThat(plan.added().get(0).columnName()).isEqualTo("new_qty");
        assertThat(plan.added().get(0).role()).isEqualTo(FieldRole.MEASURE);
        assertThat(plan.added().get(0).defaultAggregation()).isEqualTo(Aggregation.SUM);
        assertThat(plan.added().get(0).hidden()).isFalse();
        assertThat(plan.added().get(1).columnName()).isEqualTo("new_raw");
        assertThat(plan.added().get(1).role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(plan.added().get(1).defaultAggregation()).isNull();
        assertThat(plan.added().get(1).hidden()).isTrue();

        // Disappeared column
        assertThat(plan.removed()).containsExactly(disappeared);
    }

    private static void assertColumnInvalid(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ValidationFailedException.class, e -> {
            assertThat(e.fieldErrors()).hasSize(1);
            FieldErrorItem item = e.fieldErrors().getFirst();
            assertThat(item.field()).isEqualTo("sql");
            assertThat(item.code()).isEqualTo(SqlFieldAlignment.COLUMN_NAME_INVALID);
        });
    }
}
