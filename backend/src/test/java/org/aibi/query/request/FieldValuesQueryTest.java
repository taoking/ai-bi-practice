package org.aibi.query.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class FieldValuesQueryTest {

    @Test
    void factoriesProduceDatasetAndDashboardFilterEntries() {
        FieldValuesQuery dataset = FieldValuesQuery.dataset(1L, 2L, "华");
        assertThat(dataset.entry()).isEqualTo(QueryEntry.FIELD_VALUES);
        assertThat(dataset.datasetId()).isEqualTo(1L);
        assertThat(dataset.fieldId()).isEqualTo(2L);
        assertThat(dataset.q()).isEqualTo("华");

        FieldValuesQuery dashboard = FieldValuesQuery.dashboardFilter(3L, 4L, null);
        assertThat(dashboard.entry()).isEqualTo(QueryEntry.DASHBOARD_FILTER_VALUES);
        assertThat(dashboard.datasetId()).isEqualTo(3L);
        assertThat(dashboard.fieldId()).isEqualTo(4L);
        assertThat(dashboard.q()).isNull();

        FieldValuesQuery report = FieldValuesQuery.reportParameter(QueryEntry.REPORT_PARAMETER_VALUES, 5L, 6L, "东",
                true);
        assertThat(report.entry()).isEqualTo(QueryEntry.REPORT_PARAMETER_VALUES);
        assertThat(report.datasetId()).isEqualTo(5L);
        assertThat(report.fieldId()).isEqualTo(6L);
        assertThat(report.q()).isEqualTo("东");
        assertThat(report.genericErrors()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = QueryEntry.class, names = {"FIELD_VALUES", "DASHBOARD_FILTER_VALUES", "REPORT_PREVIEW",
            "REPORT_PARAMETER_VALUES"}, mode = EnumSource.Mode.EXCLUDE)
    void rejectsOtherEntries(QueryEntry entry) {
        assertThatThrownBy(() -> new FieldValuesQuery(entry, 1L, 2L, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
