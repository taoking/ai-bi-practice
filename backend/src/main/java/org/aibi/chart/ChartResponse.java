package org.aibi.chart;

import java.time.Instant;

import org.aibi.common.security.ResourceVisibility;
import org.aibi.query.spec.ChartType;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.JsonNode;

/**
 * openapi {@code Chart}: detail payload with the normalised {@code spec}. {@code description} is serialised as
 * {@code null} when absent (contract types it {@code [string, 'null']}).
 *
 * @param visibleUserCount left out of the JSON when {@code null}, see {@link ChartService#seesUserCount}
 */
record ChartResponse(
        long id,
        String name,
        String description,
        ChartType chartType,
        long datasetId,
        String datasetName,
        JsonNode spec,
        ResourceVisibility visibility,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static ChartResponse from(Chart chart, String datasetName, String ownerName, Integer visibleUserCount) {
        return new ChartResponse(
                chart.id(),
                chart.name(),
                chart.description(),
                chart.chartType(),
                chart.datasetId(),
                datasetName == null ? "" : datasetName,
                chart.spec().value(),
                chart.visibility(),
                visibleUserCount,
                chart.ownerId(),
                ownerName == null ? "" : ownerName,
                chart.version(),
                chart.createdAt(),
                chart.updatedAt());
    }

    /** openapi {@code ChartSummary}: a list item, without {@code spec}. */
    record Summary(
            long id,
            String name,
            String description,
            ChartType chartType,
            long datasetId,
            String datasetName,
            ResourceVisibility visibility,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(ChartQueries.SummaryRow row, String datasetName, String ownerName,
                Integer visibleUserCount) {
            return new Summary(
                    row.id(),
                    row.name(),
                    row.description(),
                    row.chartType(),
                    row.datasetId(),
                    datasetName == null ? "" : datasetName,
                    row.visibility(),
                    visibleUserCount,
                    row.ownerId(),
                    ownerName == null ? "" : ownerName,
                    row.version(),
                    row.createdAt(),
                    row.updatedAt());
        }
    }
}
