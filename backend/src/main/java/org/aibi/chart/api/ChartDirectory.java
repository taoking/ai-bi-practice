package org.aibi.chart.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Looks up saved charts for other modules such as {@code dashboard} (架构 §2.2, §2.3). Implemented in the
 * {@code chart} module.
 */
public interface ChartDirectory {

    /**
     * Summaries of charts without {@code spec} JSONB, one query for all IDs (ADR-005 rule 10: dashboard layout
     * validation and {@code Dashboard.charts}).
     *
     * @return by ID; IDs without a chart are missing
     */
    Map<Long, ChartSummary> findSummaries(Collection<Long> chartIds);

    /**
     * Summaries and normalised specs of charts, one query for all IDs (ADR-005 rule 10).
     *
     * @return by ID; IDs without a chart are missing
     */
    Map<Long, ChartSnapshot> findSnapshots(Collection<Long> chartIds);

    /**
     * All charts using one of these datasets, for lists filtered by datasource (US-95, 架构 §2.14.2); one query for all
     * IDs, empty when there are none.
     */
    Set<Long> findIdsByDatasets(Collection<Long> datasetIds);

    /** Single-chart lookup with summary and normalised spec (e.g. dashboard chart data endpoint). */
    default Optional<ChartSnapshot> find(long chartId) {
        return Optional.ofNullable(findSnapshots(List.of(chartId)).get(chartId));
    }
}
