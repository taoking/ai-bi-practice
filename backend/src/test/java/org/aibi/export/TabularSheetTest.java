package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.List;

import org.aibi.common.type.DataType;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link TabularSheet}, {@link TabularMerge}, {@link TabularNumberFormat} and style models. */
class TabularSheetTest {

    @Test
    void numberFormatStringsMatchContract() {
        assertThat(TabularNumberFormat.auto().toExcelFormatString()).isEqualTo("General");
        assertThat(TabularNumberFormat.integer(true).toExcelFormatString()).isEqualTo("#,##0");
        assertThat(TabularNumberFormat.integer(false).toExcelFormatString()).isEqualTo("0");
        assertThat(new TabularNumberFormat(TabularNumberFormat.Type.INTEGER, null, null).toExcelFormatString())
                .isEqualTo("#,##0");

        assertThat(new TabularNumberFormat(TabularNumberFormat.Type.DECIMAL, null, null).toExcelFormatString())
                .isEqualTo("#,##0.00");
        assertThat(TabularNumberFormat.decimal(0, true).toExcelFormatString()).isEqualTo("#,##0");
        assertThat(TabularNumberFormat.decimal(0, false).toExcelFormatString()).isEqualTo("0");
        assertThat(TabularNumberFormat.decimal(4, false).toExcelFormatString()).isEqualTo("0.0000");
        assertThat(TabularNumberFormat.decimal(8, true).toExcelFormatString()).isEqualTo("#,##0.00000000");

        assertThat(new TabularNumberFormat(TabularNumberFormat.Type.PERCENT, null, null).toExcelFormatString())
                .isEqualTo("0.0%");
        assertThat(TabularNumberFormat.percent(0).toExcelFormatString()).isEqualTo("0%");
        assertThat(TabularNumberFormat.percent(3).toExcelFormatString()).isEqualTo("0.000%");
        assertThat(TabularNumberFormat.percent(8).toExcelFormatString()).isEqualTo("0.00000000%");
    }

    @Test
    void numberFormatRejectsOutOfRangeDecimals() {
        assertThatThrownBy(() -> TabularNumberFormat.decimal(-1, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TabularNumberFormat.percent(9))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cellStyleDefaultAlignmentByDataType() {
        assertThat(TabularCellStyle.DEFAULT_INTEGER.effectiveAlign()).isEqualTo(TabularAlign.RIGHT);
        assertThat(TabularCellStyle.DEFAULT_DECIMAL.effectiveAlign()).isEqualTo(TabularAlign.RIGHT);
        assertThat(TabularCellStyle.DEFAULT_STRING.effectiveAlign()).isEqualTo(TabularAlign.LEFT);
        assertThat(TabularCellStyle.DEFAULT_DATE.effectiveAlign()).isEqualTo(TabularAlign.LEFT);
        assertThat(TabularCellStyle.DEFAULT_DATETIME.effectiveAlign()).isEqualTo(TabularAlign.LEFT);
        assertThat(TabularCellStyle.DEFAULT_BOOLEAN.effectiveAlign()).isEqualTo(TabularAlign.LEFT);
        assertThat(TabularCellStyle.of(DataType.UNKNOWN).effectiveAlign()).isEqualTo(TabularAlign.LEFT);

        TabularCellStyle explicit = new TabularCellStyle(DataType.INTEGER, null, null, TabularAlign.CENTER);
        assertThat(explicit.effectiveAlign()).isEqualTo(TabularAlign.CENTER);
    }

    @Test
    void mergeValidationAndOfSpan() {
        TabularMerge span = TabularMerge.ofSpan(2, 3, 4, 2);
        assertThat(span).isEqualTo(new TabularMerge(2, 5, 3, 4));
        assertThat(span.overlaps(new TabularMerge(5, 6, 4, 5))).isTrue();
        assertThat(span.overlaps(new TabularMerge(6, 7, 3, 4))).isFalse();

        assertThatThrownBy(() -> new TabularMerge(1, 1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TabularMerge.ofSpan(1, 1, 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TabularMerge(3, 2, 1, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sheetValidationCatchesBadBoundsWidthsAndOverlappingMerges() {
        assertThatThrownBy(() -> new TabularSheet("s", -1, 1, null, List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TabularSheet("s", 1, TabularSheet.MAX_EXCEL_COLUMNS + 1, null, List.of(),
                List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new TabularSheet("s", 1, 2, List.of(100), List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("columnWidthsPx");

        assertThatThrownBy(() -> new TabularSheet("s", 1, 2, Arrays.asList(100, 0), List.of(), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive");

        assertThatThrownBy(() -> new TabularSheet("s", 2, 2, null,
                List.of(new TabularCell(3, 1, "x", TabularCellStyle.DEFAULT_STRING)), List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("outside sheet bounds");

        assertThatThrownBy(() -> new TabularSheet("s", 3, 3, null, List.of(),
                List.of(new TabularMerge(1, 2, 1, 2), new TabularMerge(2, 3, 2, 3)), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("overlap");
    }

    @Test
    void sheetAllowsNullElementsInColumnWidthsPxAndEmptySheet() {
        TabularSheet sheet = new TabularSheet("s", 0, 2, Arrays.asList(120, null), null, null, null);
        assertThat(sheet.columnWidthsPx()).containsExactly(120, null);
        assertThat(sheet.cells()).isEmpty();
        assertThat(sheet.merges()).isEmpty();
        assertThat(sheet.footerLines()).isEmpty();
    }
}
