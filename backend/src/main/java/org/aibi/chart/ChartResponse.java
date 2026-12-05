package org.aibi.chart;

import java.time.Instant;

import org.aibi.query.spec.ChartType;

import tools.jackson.databind.JsonNode;

/**
 * openapi {@code Chart}: detail payload with the normalised {@code spec}. {@code description} is serialised as
 * {@code null} when absent (contract types it {@code [string, 'null']}).
 */
record ChartResponse(
        long id,
        String name,
        String description,
        ChartType chartType,
        long datasetId,
        String datasetName,
        JsonNode spec,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static ChartResponse from(Chart chart, String datasetName, String ownerName) {
        return new ChartResponse(
                chart.id(),
                chart.name(),
                chart.description(),
                chart.chartType(),
                chart.datasetId(),
                datasetName == null ? "" : datasetName,
                chart.spec().value(),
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
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(ChartQueries.SummaryRow row, String datasetName, String ownerName) {
            return new Summary(
                    row.id(),
                    row.name(),
                    row.description(),
                    row.chartType(),
                    row.datasetId(),
                    datasetName == null ? "" : datasetName,
                    row.ownerId(),
                    ownerName == null ? "" : ownerName,
                    row.version(),
                    row.createdAt(),
                    row.updatedAt());
        }
    }
}
