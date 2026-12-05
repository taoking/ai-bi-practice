package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Defaults of US-30 when building fields from synced metadata ({@link DatasetField#fromColumn}). */
class DatasetFieldTest {

    @ParameterizedTest
    @EnumSource(value = DataType.class, names = {"INTEGER", "DECIMAL"})
    void numericColumnsDefaultToMeasureWithSumAndVisible(DataType type) {
        DatasetField field = DatasetField.fromColumn("amount", 2, "numeric(10,2)", type, false);

        assertThat(field.columnName()).isEqualTo("amount");
        assertThat(field.ordinal()).isEqualTo(2);
        assertThat(field.dbType()).isEqualTo("numeric(10,2)");
        assertThat(field.dataType()).isEqualTo(type);
        assertThat(field.tzAware()).isFalse();
        assertThat(field.displayName()).isEqualTo("amount");
        assertThat(field.role()).isEqualTo(FieldRole.MEASURE);
        assertThat(field.defaultAggregation()).isEqualTo(Aggregation.SUM);
        assertThat(field.hidden()).isFalse();
        assertThat(field.description()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = DataType.class, names = {"STRING", "DATE", "DATETIME", "BOOLEAN"})
    void nonNumericKnownColumnsDefaultToVisibleDimensionWithoutAggregation(DataType type) {
        DatasetField field = DatasetField.fromColumn("created_at", 3, "timestamptz", type, true);

        assertThat(field.displayName()).isEqualTo("created_at");
        assertThat(field.role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(field.defaultAggregation()).isNull();
        assertThat(field.hidden()).isFalse();
        assertThat(field.tzAware()).isTrue();
    }

    @Test
    void unknownColumnsDefaultToHiddenDimensionWithoutAggregation() {
        DatasetField field = DatasetField.fromColumn("payload", 1, "jsonb", DataType.UNKNOWN, false);

        assertThat(field.displayName()).isEqualTo("payload");
        assertThat(field.role()).isEqualTo(FieldRole.DIMENSION);
        assertThat(field.defaultAggregation()).isNull();
        assertThat(field.hidden()).isTrue();
    }

    @Test
    void longColumnNameIsCutToSixtyFourCodePointsAndBlankBecomesFallback() {
        String emoji = "\uD83D\uDE00"; // 1 code point, 2 UTF-16 chars
        String longName = emoji.repeat(70);
        String cut = DatasetField.defaultDisplayName(longName, 1);
        assertThat(cut.codePointCount(0, cut.length())).isEqualTo(64);
        assertThat(cut).isEqualTo(emoji.repeat(64));

        assertThat(DatasetField.defaultDisplayName("   ", 4)).isEqualTo("字段 4");
        assertThat(DatasetField.defaultDisplayName(" ".repeat(64) + "tail", 5)).isEqualTo("字段 5");
    }
}
