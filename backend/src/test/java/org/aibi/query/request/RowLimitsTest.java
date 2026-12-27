package org.aibi.query.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** PRD US-25: default row counts per entry, capped by {@code BI_QUERY_MAX_ROWS}. */
class RowLimitsTest {

    @Test
    void theDefaultsOfUs25() {
        assertThat(RowLimits.CHART).isEqualTo(1000);
        assertThat(RowLimits.PIE).isEqualTo(50);
        assertThat(RowLimits.KPI).isEqualTo(1);
        assertThat(RowLimits.PREVIEW).isEqualTo(100);
        assertThat(RowLimits.FIELD_VALUES).isEqualTo(1000);
    }

    @Test
    void previewsGetOneHundredRowsAndFieldValuesOneThousand() {
        assertThat(RowLimits.defaultFor(QueryEntry.TABLE_PREVIEW)).isEqualTo(100);
        assertThat(RowLimits.defaultFor(QueryEntry.DATASET_PREVIEW)).isEqualTo(100);
        assertThat(RowLimits.defaultFor(QueryEntry.SQL_DRY_RUN)).isEqualTo(100);
        assertThat(RowLimits.defaultFor(QueryEntry.FIELD_VALUES)).isEqualTo(1000);
        assertThat(RowLimits.defaultFor(QueryEntry.DASHBOARD_FILTER_VALUES)).isEqualTo(1000);
        assertThat(RowLimits.defaultFor(QueryEntry.REPORT_PARAMETER_VALUES)).isEqualTo(1000);
        assertThat(RowLimits.defaultFor(QueryEntry.SQL_FIELD_INFERENCE)).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"CHART_PREVIEW", "CHART_DATA", "DASHBOARD_CHART_DATA",
            "CHART_EXPORT", "DASHBOARD_CHART_EXPORT"})
    void chartEntriesDependOnTheChartType(QueryEntry entry) {
        assertThatThrownBy(() -> RowLimits.defaultFor(entry)).isInstanceOf(IllegalArgumentException.class);
    }

    /** Every query of a report has {@code BI_QUERY_MAX_ROWS} as its limit. */
    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"REPORT_PREVIEW", "REPORT_DATA", "REPORT_EXPORT"})
    void reportsHaveNoDefault(QueryEntry entry) {
        assertThatThrownBy(() -> RowLimits.defaultFor(entry)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDefaultAboveTheMaximumIsLoweredToIt() {
        assertThat(RowLimits.capped(RowLimits.PREVIEW, 10000)).isEqualTo(100);
        assertThat(RowLimits.capped(RowLimits.PREVIEW, 100)).isEqualTo(100);
        assertThat(RowLimits.capped(RowLimits.FIELD_VALUES, 20)).isEqualTo(20);
    }
}
