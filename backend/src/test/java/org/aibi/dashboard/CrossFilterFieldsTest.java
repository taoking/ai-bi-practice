package org.aibi.dashboard;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.type.DataType;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.ChartType;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link CrossFilterFields}: the table in openapi {@code DashboardCrossFilter}, and loading. */
class CrossFilterFieldsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String MEASURES = "\"measures\": [{\"fieldId\": 9, \"aggregation\": \"COUNT\"}]";
    private static final Map<Long, DataType> TYPES = Map.of(1L, DataType.STRING, 2L, DataType.DATE,
            9L, DataType.INTEGER);
    private static final ChartSpec.Dimension REGION = new ChartSpec.Dimension(1L, null);
    private static final ChartSpec.Dimension MONTH = new ChartSpec.Dimension(2L, TimeGrain.MONTH);

    @Test
    void dimensionsComeFromTheChannelsOfEachChartType() {
        String month = "{\"fieldId\": 2, \"timeGrain\": \"MONTH\"}";
        for (String type : List.of("BAR", "LINE")) {
            Set<ChartSpec.Dimension> fields = of(type, "\"dimensions\": [" + month + "], \"series\": [{\"fieldId\": 1}]");
            assertThat(fields).as(type).containsExactlyInAnyOrder(MONTH, REGION);
            // Swapping the X axis and the series changes nothing.
            assertThat(of(type, "\"dimensions\": [{\"fieldId\": 1}], \"series\": [" + month + "]")).isEqualTo(fields);
        }
        assertThat(of("PIE", "\"dimensions\": [{\"fieldId\": 1}]")).containsExactly(REGION);
        assertThat(of("TABLE", "\"mode\": \"AGGREGATE\", \"dimensions\": [{\"fieldId\": 1}, " + month + "]"))
                .containsExactlyInAnyOrder(REGION, MONTH);
        assertThat(CrossFilterFields.of(ChartSpecParser.parse(JSON.readTree("""
                {"specVersion": 1, "datasetId": 10, "chartType": "TABLE", "mode": "DETAIL",
                 "columns": [{"fieldId": 1}, {"fieldId": 2}]}""")), TYPES::get)).isEmpty();
        assertThat(of("KPI", "\"options\": {}")).isEmpty();
        assertThat(of("PIVOT", "\"dimensions\": [{\"fieldId\": 1}], \"series\": [" + month + "]")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "STRING,,true", "INTEGER,,true", "BOOLEAN,,true", "DATE,,true", "DATE,WEEK,true", "DATETIME,DAY,true",
            "DECIMAL,,false", "DATETIME,,false",
            // The field changed after the chart was saved.
            "UNKNOWN,,false", ",,false", "STRING,MONTH,false"})
    void theFieldTypeDecidesWhetherADimensionIsClickable(DataType type, TimeGrain grain, boolean clickable) {
        String json = grain == null ? "{\"fieldId\": 1}" : "{\"fieldId\": 1, \"timeGrain\": \"" + grain + "\"}";
        ChartSpec spec = ChartSpecParser.parse(JSON.readTree(spec("PIE", "\"dimensions\": [" + json + "]")));

        assertThat(CrossFilterFields.of(spec, id -> type)).isEqualTo(
                clickable ? Set.of(new ChartSpec.Dimension(1L, grain)) : Set.of());
    }

    @Test
    void loadsTheChartsOnceAndEachDatasetOnceAndSurvivesABrokenSpec() {
        ChartDirectory charts = mock(ChartDirectory.class);
        DatasetLookup datasets = mock(DatasetLookup.class);
        CrossFilterFields crossFilterFields = new CrossFilterFields(charts, datasets);

        assertThat(crossFilterFields.load(List.of())).isEmpty();
        verifyNoInteractions(charts, datasets);

        String pie = spec("PIE", "\"dimensions\": [{\"fieldId\": 1}]");
        when(charts.findSnapshots(anyCollection())).thenReturn(Map.of(
                5L, snapshot(5L, pie), 6L, snapshot(6L, pie), 7L, snapshot(7L, "{\"chartType\": \"PIE\"}")));
        when(datasets.find(10L)).thenReturn(Optional.of(new DatasetLookup.Dataset(10L, 1L, DatasetKind.TABLE, "s", "t",
                null, List.of(new DatasetLookup.Field(1L, "region", 1, DataType.STRING, false, "区域",
                        FieldRole.DIMENSION, null, false)))));

        assertThat(crossFilterFields.load(List.of(5L, 6L, 7L, 8L))).isEqualTo(Map.of(
                5L, new CrossFilterFields.Source(10L, Set.of(REGION)),
                6L, new CrossFilterFields.Source(10L, Set.of(REGION)),
                7L, new CrossFilterFields.Source(10L, Set.of())));
        verify(charts, times(1)).findSnapshots(anyCollection());
        verify(datasets, times(1)).find(anyLong());
    }

    @Test
    void staleComparesFieldsAndGrainsAsASet() {
        DashboardLayoutItem item = new DashboardLayoutItem(5L, 0, 0, 6, 4,
                new DashboardLayoutItem.CrossFilter(List.of(REGION, MONTH), List.of()));

        assertThat(isStale(item, Set.of(MONTH, REGION))).isFalse();
        assertThat(isStale(item, Set.of(REGION))).isTrue();
        assertThat(isStale(item, Set.of(REGION, MONTH, new ChartSpec.Dimension(3L, null)))).isTrue();
        assertThat(isStale(item, Set.of(REGION, new ChartSpec.Dimension(2L, TimeGrain.YEAR)))).isTrue();
        assertThat(isStale(item, Set.of())).isTrue();
        assertThat(CrossFilterFields.isStale(item, Map.of())).isTrue();
    }

    private static boolean isStale(DashboardLayoutItem item, Set<ChartSpec.Dimension> current) {
        return CrossFilterFields.isStale(item, Map.of(5L, new CrossFilterFields.Source(10L, current)));
    }

    private static Set<ChartSpec.Dimension> of(String chartType, String properties) {
        return CrossFilterFields.of(ChartSpecParser.parse(JSON.readTree(spec(chartType, properties))), TYPES::get);
    }

    private static String spec(String chartType, String properties) {
        return "{\"specVersion\": 1, \"datasetId\": 10, \"chartType\": \"" + chartType + "\", " + MEASURES + ", "
                + properties + "}";
    }

    private static ChartSnapshot snapshot(long id, String spec) {
        return new ChartSnapshot(id, "图" + id, ChartType.PIE, 10L, ALL_USERS, 2L, JSON.readTree(spec));
    }
}
