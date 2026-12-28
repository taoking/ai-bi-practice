package org.aibi.chart;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.chart.api.ChartSummary;
import org.aibi.common.security.CurrentUser;
import org.springframework.stereotype.Component;

/** {@link ChartDirectory} on the {@code chart} table. */
@Component
class StoredChartDirectory implements ChartDirectory {

    private final ChartQueries queries;

    StoredChartDirectory(ChartQueries queries) {
        this.queries = queries;
    }

    @Override
    public Map<Long, ChartSummary> findSummaries(Collection<Long> chartIds) {
        return queries.findSummaries(chartIds);
    }

    @Override
    public Map<Long, ChartSnapshot> findSnapshots(Collection<Long> chartIds) {
        return queries.findSnapshots(chartIds);
    }

    @Override
    public Set<Long> findVisibleIds(CurrentUser user, Collection<Long> chartIds) {
        return chartIds.isEmpty() ? Set.of() : queries.findVisibleIds(user, chartIds);
    }

    @Override
    public Set<Long> findIdsByDatasets(Collection<Long> datasetIds) {
        return datasetIds.isEmpty() ? Set.of() : queries.findIdsByDatasets(datasetIds);
    }
}
