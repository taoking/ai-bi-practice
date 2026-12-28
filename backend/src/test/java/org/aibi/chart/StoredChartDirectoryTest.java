package org.aibi.chart;

import static org.aibi.common.security.ResourceVisibility.ALL_USERS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.Role;
import org.aibi.query.spec.ChartType;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link StoredChartDirectory} and {@link org.aibi.chart.api.ChartDirectory} (架构 §2.2). */
class StoredChartDirectoryTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void delegatesBatchSummarySnapshotAndSingleLookupsToChartQueries() {
        ChartQueries queries = mock(ChartQueries.class);
        StoredChartDirectory directory = new StoredChartDirectory(queries);

        ChartSummary s1 = new ChartSummary(1L, "柱状图", ChartType.BAR, 10L, ALL_USERS, 2L);
        JsonNode spec = JSON.readTree("{\"specVersion\":1,\"chartType\":\"PIE\",\"datasetId\":10}");
        ChartSnapshot snap1 = new ChartSnapshot(1L, "饼图", ChartType.PIE, 10L, ALL_USERS, 2L, spec);

        when(queries.findSummaries(List.of(1L, 2L))).thenReturn(Map.of(1L, s1));
        when(queries.findSnapshots(List.of(1L, 2L))).thenReturn(Map.of(1L, snap1));
        when(queries.findSnapshots(List.of(1L))).thenReturn(Map.of(1L, snap1));
        when(queries.findSnapshots(List.of(99L))).thenReturn(Map.of());

        assertThat(directory.findSummaries(List.of(1L, 2L))).containsOnly(Map.entry(1L, s1));
        assertThat(directory.findSnapshots(List.of(1L, 2L))).containsOnly(Map.entry(1L, snap1));
        assertThat(directory.find(1L)).contains(snap1);
        assertThat(directory.find(99L)).isEmpty();
        assertThat(snap1.summary()).isEqualTo(new ChartSummary(1L, "饼图", ChartType.PIE, 10L, ALL_USERS, 2L));

        verify(queries).findSummaries(List.of(1L, 2L));
        verify(queries).findSnapshots(List.of(1L, 2L));
    }

    @Test
    void asksForAllVisibleChartsAtOnceAndNotAtAllForNone() {
        ChartQueries queries = mock(ChartQueries.class);
        StoredChartDirectory directory = new StoredChartDirectory(queries);
        CurrentUser viewer = new CurrentUser(7L, Role.VIEWER);
        when(queries.findVisibleIds(viewer, List.of(1L, 2L, 3L))).thenReturn(Set.of(1L, 3L));
        when(queries.findVisibleIds(viewer, List.of(1L))).thenReturn(Set.of(1L));

        assertThat(directory.findVisibleIds(viewer, List.of())).isEmpty();
        verifyNoInteractions(queries);
        assertThat(directory.findVisibleIds(viewer, List.of(1L, 2L, 3L))).containsExactlyInAnyOrder(1L, 3L);
        verify(queries).findVisibleIds(any(), any());
        assertThat(directory.canSee(viewer, 1L)).isTrue();
        assertThat(directory.canSee(viewer, 2L)).isFalse();
    }

    @Test
    void findsChartsByDatasetsWithoutAQueryWhenThereAreNone() {
        ChartQueries queries = mock(ChartQueries.class);
        StoredChartDirectory directory = new StoredChartDirectory(queries);
        when(queries.findIdsByDatasets(List.of(10L, 11L))).thenReturn(Set.of(1L, 2L));

        assertThat(directory.findIdsByDatasets(List.of())).isEmpty();
        verifyNoInteractions(queries);
        assertThat(directory.findIdsByDatasets(List.of(10L, 11L))).containsExactlyInAnyOrder(1L, 2L);
    }
}
