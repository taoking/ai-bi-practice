package org.aibi.chart;

import java.time.Instant;

import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.query.spec.ChartType;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The chart aggregate root, table {@code chart} (数据模型 §3.8). {@code chartType}, {@code datasetId} and
 * {@code specVersion} are denormalised from {@code spec} for list queries and foreign keys; every write keeps them in
 * sync with {@code spec}. Referenced fields live in the derived {@code chart_field_usage} table written by
 * {@link ChartFieldUsageWriter}.
 *
 * @param ownerId the creator, never changes (PRD US-07)
 * @param version {@code null} for a new chart; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("chart")
record Chart(
        @Id Long id,
        String name,
        String description,
        ChartType chartType,
        long datasetId,
        int specVersion,
        ChartSpecJson spec,
        ResourceVisibility visibility,
        long ownerId,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) implements OwnedResource {

    /**
     * A new chart (US-51), for specific users with nobody on the list yet: only its owner and ADMINs see it
     * (按人可见范围设计 §2.3). The default of the column stays {@code ALL_USERS}, for charts from before v2.0.
     */
    static Chart create(String name, String description, ChartType chartType, long datasetId, int specVersion,
            ChartSpecJson spec, long ownerId, Instant now) {
        return new Chart(null, name, description, chartType, datasetId, specVersion, spec,
                ResourceVisibility.SPECIFIC_USERS, ownerId, null, now, now);
    }

    /** Name, description and spec replaced (PUT), with the request's version (ADR-005 rule 5). The visibility stays. */
    Chart withChanges(String newName, String newDescription, ChartType newChartType, long newDatasetId,
            int newSpecVersion, ChartSpecJson newSpec, long requestVersion, Instant now) {
        return new Chart(id, newName, newDescription, newChartType, newDatasetId, newSpecVersion, newSpec,
                visibility, ownerId, requestVersion, createdAt, now);
    }
}
