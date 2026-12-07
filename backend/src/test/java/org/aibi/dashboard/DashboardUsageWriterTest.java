package org.aibi.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

/** Unit tests for {@link DashboardUsageWriter}: delete-then-batch-insert order, sorting, deduplication, and empty lists. */
class DashboardUsageWriterTest {

    @Test
    @SuppressWarnings("unchecked")
    void replacesChartsInDeleteThenSortedUniqueInsertOrder() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        DashboardUsageWriter writer = new DashboardUsageWriter(jdbc);

        writer.replaceCharts(42L, List.of(9L, 3L, 9L, 5L));

        ArgumentCaptor<Collection<Long>> batchCaptor = ArgumentCaptor.forClass(Collection.class);
        InOrder order = inOrder(jdbc);
        order.verify(jdbc).update("DELETE FROM dashboard_chart WHERE dashboard_id = ?", 42L);
        order.verify(jdbc).batchUpdate(
                eq("INSERT INTO dashboard_chart (dashboard_id, chart_id) VALUES (?, ?)"),
                batchCaptor.capture(),
                eq(DashboardUsageWriter.BATCH_SIZE),
                any(ParameterizedPreparedStatementSetter.class));
        assertThat(batchCaptor.getValue()).containsExactly(3L, 5L, 9L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void replacesFilterUsagesInDeleteThenSortedFilterIdOrder() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        DashboardUsageWriter writer = new DashboardUsageWriter(jdbc);

        DashboardUsageWriter.FilterUsage uB = new DashboardUsageWriter.FilterUsage("f-b", 10L, 102L);
        DashboardUsageWriter.FilterUsage uA = new DashboardUsageWriter.FilterUsage("f-a", 10L, 101L);
        writer.replaceFilterUsages(42L, List.of(uB, uA));

        ArgumentCaptor<Collection<DashboardUsageWriter.FilterUsage>> batchCaptor = ArgumentCaptor.forClass(Collection.class);
        InOrder order = inOrder(jdbc);
        order.verify(jdbc).update("DELETE FROM dashboard_filter_usage WHERE dashboard_id = ?", 42L);
        order.verify(jdbc).batchUpdate(
                eq("INSERT INTO dashboard_filter_usage (dashboard_id, filter_id, dataset_id, field_id) VALUES (?, ?, ?, ?)"),
                batchCaptor.capture(),
                eq(DashboardUsageWriter.BATCH_SIZE),
                any(ParameterizedPreparedStatementSetter.class));
        assertThat(batchCaptor.getValue()).containsExactly(uA, uB);
    }

    @Test
    @SuppressWarnings("unchecked")
    void emptyListsOnlyDeleteWithoutBatchInsert() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        DashboardUsageWriter writer = new DashboardUsageWriter(jdbc);

        writer.replaceCharts(42L, List.of());
        writer.replaceFilterUsages(42L, List.of());

        verify(jdbc).update("DELETE FROM dashboard_chart WHERE dashboard_id = ?", 42L);
        verify(jdbc).update("DELETE FROM dashboard_filter_usage WHERE dashboard_id = ?", 42L);
        verify(jdbc, never()).batchUpdate(anyString(), anyCollection(), anyInt(),
                any(ParameterizedPreparedStatementSetter.class));
    }

    private static Collection<Object> anyCollection() {
        return org.mockito.ArgumentMatchers.anyCollection();
    }
}
