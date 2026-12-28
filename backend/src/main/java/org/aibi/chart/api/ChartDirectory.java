package org.aibi.chart.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.security.CurrentUser;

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
     * Which of these charts {@code user} may see now (PRD US-98, 架构 §2.18.3), one query for all IDs. The lookups above
     * do not check that: they return every chart, with its visibility and owner.
     *
     * @return only charts that exist, for an ADMIN all of those
     */
    Set<Long> findVisibleIds(CurrentUser user, Collection<Long> chartIds);

    /** {@link #findVisibleIds} for a single chart; {@code false} also when there is none with this ID. */
    default boolean canSee(CurrentUser user, long chartId) {
        return findVisibleIds(user, List.of(chartId)).contains(chartId);
    }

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
