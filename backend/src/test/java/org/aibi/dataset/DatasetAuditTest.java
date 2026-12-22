package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.aibi.common.audit.AuditAction;
import org.aibi.common.audit.AuditEvent;
import org.aibi.common.audit.AuditTargetType;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The audit events of dataset writes: exactly the keys of openapi {@code AuditLog.details}, no SQL text. */
class DatasetAuditTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final DatasetField REGION = new DatasetField(1L, 50L, "region", 1, "varchar", DataType.STRING, false,
            "region", FieldRole.DIMENSION, null, false, "old");
    private static final DatasetField AMOUNT = new DatasetField(2L, 50L, "amount", 2, "numeric", DataType.DECIMAL, false,
            "amount", FieldRole.MEASURE, Aggregation.SUM, false, null);

    /** Fingerprints from {@code printf %s '<sql>' | shasum -a 256 | cut -c1-16}. */
    @Test
    void sqlIsReplacedByLengthAndFingerprint() {
        Dataset before = sql("SELECT 1 AS a");
        Dataset after = sql("SELECT '机密' AS a");

        assertThat(DatasetAudit.created(before)).isEqualTo(event(AuditAction.DATASET_CREATED, Map.of("kind", "SQL",
                "datasourceId", 10L, "sqlLength", 13, "datasetSqlSha256", "ef9048cf6db71236")));
        assertThat(DatasetAudit.sqlUpdated(before, after, 2, 1)).isEqualTo(event(AuditAction.DATASET_SQL_UPDATED,
                Map.of("sqlLengthFrom", 13, "sqlLengthTo", 16, "datasetSqlSha256From", "ef9048cf6db71236",
                        "datasetSqlSha256To", "00230d8b6ddc223a", "fieldsAdded", 2, "fieldsRemoved", 1)));
    }

    static Stream<UnaryOperator<DatasetField>> fieldSettings() {
        return Stream.of(
                f -> f.withSettings("金额", f.role(), f.defaultAggregation(), f.hidden(), f.description()),
                f -> f.withSettings(f.displayName(), FieldRole.DIMENSION, null, f.hidden(), f.description()),
                f -> f.withSettings(f.displayName(), f.role(), Aggregation.AVG, f.hidden(), f.description()),
                f -> f.withSettings(f.displayName(), f.role(), f.defaultAggregation(), true, f.description()),
                f -> f.withSettings(f.displayName(), f.role(), f.defaultAggregation(), f.hidden(), "new"));
    }

    @ParameterizedTest
    @MethodSource("fieldSettings")
    void everyFieldSettingCounts(UnaryOperator<DatasetField> change) {
        Dataset dataset = sql("SELECT 1 AS a");

        assertThat(DatasetAudit.updated(dataset, dataset, List.of(REGION, AMOUNT),
                List.of(REGION, change.apply(AMOUNT))))
                .isEqualTo(event(AuditAction.DATASET_UPDATED,
                        Map.of("changedFields", List.of("fields"), "changedFieldCount", 1)));
    }

    private static Dataset sql(String text) {
        return new Dataset(50L, "数据集", null, DatasetKind.SQL, 10L, null, null, text, 20L, 0L, NOW, NOW);
    }

    private static AuditEvent event(AuditAction action, Map<String, Object> details) {
        return AuditEvent.of(action, AuditTargetType.DATASET, 50L, "数据集", details);
    }
}
