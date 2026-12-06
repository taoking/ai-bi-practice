package org.aibi.query.request;

import java.util.Objects;

/**
 * Request to enumerate distinct non-null values of a dataset field through {@code QueryService} (PRD US-35, 架构
 * §2.6.1): dataset field values ({@code FIELD_VALUES}) or dashboard filter values ({@code DASHBOARD_FILTER_VALUES}).
 *
 * @param q optional search text (case-insensitive contains after stripping whitespace; {@code null} or blank = no search)
 */
public record FieldValuesQuery(QueryEntry entry, long datasetId, long fieldId, String q) implements QueryRequest {

    public FieldValuesQuery {
        Objects.requireNonNull(entry, "entry");
        if (entry != QueryEntry.FIELD_VALUES && entry != QueryEntry.DASHBOARD_FILTER_VALUES) {
            throw new IllegalArgumentException("FieldValuesQuery does not support entry " + entry);
        }
    }

    /** Dataset field values ({@code GET /api/datasets/{id}/fields/{fieldId}/values}). */
    public static FieldValuesQuery dataset(long datasetId, long fieldId, String q) {
        return new FieldValuesQuery(QueryEntry.FIELD_VALUES, datasetId, fieldId, q);
    }

    /** Dashboard filter values ({@code GET /api/dashboards/{id}/filters/{filterId}/values}). */
    public static FieldValuesQuery dashboardFilter(long datasetId, long fieldId, String q) {
        return new FieldValuesQuery(QueryEntry.DASHBOARD_FILTER_VALUES, datasetId, fieldId, q);
    }
}
