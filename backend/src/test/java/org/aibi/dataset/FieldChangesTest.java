package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Business checks of {@code PUT /api/datasets/{id}} field updates (US-31, {@link FieldChanges}). */
class FieldChangesTest {

    static final DatasetField REGION = new DatasetField(10L, 1L, "region", 1, "text", DataType.STRING, false,
            "region", FieldRole.DIMENSION, null, false, null);
    static final DatasetField AMOUNT = new DatasetField(11L, 1L, "amount", 2, "numeric(10,2)", DataType.DECIMAL, false,
            "amount", FieldRole.MEASURE, Aggregation.SUM, false, null);
    static final DatasetField ORDER_DATE = new DatasetField(12L, 1L, "order_date", 3, "date", DataType.DATE, false,
            "order_date", FieldRole.DIMENSION, null, false, null);
    static final DatasetField PAYLOAD = new DatasetField(13L, 1L, "payload", 4, "jsonb", DataType.UNKNOWN, false,
            "payload", FieldRole.DIMENSION, null, true, null);

    @Test
    void updatesEditableSettingsPreservesOrderAndImmutableMetadata() {
        // Reversed input order: output still follows stored ordinal order.
        List<DatasetField> updated = FieldChanges.apply(List.of(REGION, AMOUNT, ORDER_DATE, PAYLOAD), List.of(
                new DatasetRequests.FieldUpdate(13L, "  原始报文 ", FieldRole.DIMENSION, null, false, "json"),
                new DatasetRequests.FieldUpdate(12L, "下单日期", FieldRole.MEASURE, Aggregation.MAX, false, null),
                new DatasetRequests.FieldUpdate(11L, "销售额", FieldRole.DIMENSION, null, true, "元"),
                new DatasetRequests.FieldUpdate(10L, "大区", FieldRole.MEASURE, Aggregation.COUNT, false, "区域")));

        assertThat(updated).extracting(DatasetField::id).containsExactly(10L, 11L, 12L, 13L);
        assertThat(updated.get(0)).isEqualTo(new DatasetField(10L, 1L, "region", 1, "text", DataType.STRING, false,
                "大区", FieldRole.MEASURE, Aggregation.COUNT, false, "区域"));
        assertThat(updated.get(1)).isEqualTo(new DatasetField(11L, 1L, "amount", 2, "numeric(10,2)", DataType.DECIMAL,
                false, "销售额", FieldRole.DIMENSION, null, true, "元"));
        assertThat(updated.get(2)).isEqualTo(new DatasetField(12L, 1L, "order_date", 3, "date", DataType.DATE, false,
                "下单日期", FieldRole.MEASURE, Aggregation.MAX, false, null));
        assertThat(updated.get(3)).isEqualTo(new DatasetField(13L, 1L, "payload", 4, "jsonb", DataType.UNKNOWN, false,
                "原始报文", FieldRole.DIMENSION, null, false, "json"));
    }

    @ParameterizedTest
    @EnumSource(value = Aggregation.class, names = {"COUNT", "COUNT_DISTINCT"})
    void nonNumericFieldCanBecomeMeasureWithCountOrCountDistinct(Aggregation aggregation) {
        DatasetField flag = new DatasetField(20L, 1L, "active", 1, "boolean", DataType.BOOLEAN, false,
                "active", FieldRole.DIMENSION, null, false, null);

        List<DatasetField> updated = FieldChanges.apply(List.of(flag), List.of(
                new DatasetRequests.FieldUpdate(20L, "活跃", FieldRole.MEASURE, aggregation, false, null)));

        assertThat(updated.getFirst().role()).isEqualTo(FieldRole.MEASURE);
        assertThat(updated.getFirst().defaultAggregation()).isEqualTo(aggregation);
    }

    @ParameterizedTest
    @EnumSource(value = Aggregation.class, names = {"SUM", "AVG", "MIN", "MAX"})
    void stringFieldRejectsNumericAndTemporalAggregations(Aggregation aggregation) {
        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> FieldChanges.apply(List.of(REGION), List.of(
                        new DatasetRequests.FieldUpdate(10L, "大区", FieldRole.MEASURE, aggregation, false, null))));

        assertThat(ex.fieldErrors()).containsExactly(new FieldErrorItem("fields[0].defaultAggregation",
                FieldChanges.TYPE_MISMATCH, "默认聚合 " + aggregation + " 不能用于 STRING 类型的字段"));
    }

    @ParameterizedTest
    @EnumSource(value = Aggregation.class, names = {"SUM", "AVG"})
    void dateFieldRejectsSumAndAvg(Aggregation aggregation) {
        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> FieldChanges.apply(List.of(ORDER_DATE), List.of(
                        new DatasetRequests.FieldUpdate(12L, "日期", FieldRole.MEASURE, aggregation, false, null))));

        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("fields[0].defaultAggregation",
                        FieldChanges.TYPE_MISMATCH));
    }

    @Test
    void unknownFieldCannotBeMeasureAndAllProblemsAreReportedTogether() {
        ValidationFailedException ex = catchThrowableOfType(ValidationFailedException.class,
                () -> FieldChanges.apply(List.of(REGION, AMOUNT, ORDER_DATE, PAYLOAD), List.of(
                        new DatasetRequests.FieldUpdate(999L, "未知", FieldRole.DIMENSION, null, false, null),
                        new DatasetRequests.FieldUpdate(10L, "大区", FieldRole.DIMENSION, Aggregation.COUNT, false, null),
                        new DatasetRequests.FieldUpdate(10L, "重复", FieldRole.DIMENSION, null, false, null),
                        new DatasetRequests.FieldUpdate(11L, "销售额", FieldRole.MEASURE, null, false, null),
                        new DatasetRequests.FieldUpdate(13L, "报文", FieldRole.MEASURE, Aggregation.COUNT, false, null))));

        assertThat(ex.fieldErrors()).extracting(FieldErrorItem::field, FieldErrorItem::code).containsExactly(
                org.assertj.core.groups.Tuple.tuple("fields[0].id", FieldChanges.NOT_FOUND),
                org.assertj.core.groups.Tuple.tuple("fields[1].defaultAggregation", FieldErrorItem.INVALID_VALUE),
                org.assertj.core.groups.Tuple.tuple("fields[2].id", FieldChanges.DUPLICATE),
                org.assertj.core.groups.Tuple.tuple("fields[3].defaultAggregation", FieldErrorItem.REQUIRED),
                org.assertj.core.groups.Tuple.tuple("fields[4].role", FieldChanges.TYPE_MISMATCH),
                org.assertj.core.groups.Tuple.tuple("fields", FieldErrorItem.REQUIRED));
    }
}
