package org.aibi.query.request;

import java.util.Objects;

/**
 * Request to enumerate distinct non-null values of a dataset field through {@code QueryService} (PRD US-35, 架构
 * §2.6.1): dataset field values ({@code FIELD_VALUES}), dashboard filter values ({@code DASHBOARD_FILTER_VALUES}),
 * or report parameter option values ({@code REPORT_PREVIEW} when unpublished, {@code REPORT_PARAMETER_VALUES} when
 * published).
 *
 * @param q             optional search text (case-insensitive contains after stripping whitespace; {@code null} or blank
 *                      = no search)
 * @param genericErrors database and SQL check errors read as for a VIEWER, whatever the role
 */
public record FieldValuesQuery(QueryEntry entry, long datasetId, long fieldId, String q,
        boolean genericErrors) implements QueryRequest {

    public FieldValuesQuery {
        Objects.requireNonNull(entry, "entry");
        if (entry != QueryEntry.FIELD_VALUES && entry != QueryEntry.DASHBOARD_FILTER_VALUES
                && entry != QueryEntry.REPORT_PREVIEW && entry != QueryEntry.REPORT_PARAMETER_VALUES) {
            throw new IllegalArgumentException("FieldValuesQuery does not support entry " + entry);
        }
    }

    public FieldValuesQuery(QueryEntry entry, long datasetId, long fieldId, String q) {
        this(entry, datasetId, fieldId, q, false);
    }

    /** Dataset field values ({@code GET /api/datasets/{id}/fields/{fieldId}/values}). */
    public static FieldValuesQuery dataset(long datasetId, long fieldId, String q) {
        return new FieldValuesQuery(QueryEntry.FIELD_VALUES, datasetId, fieldId, q, false);
    }

    /** Dashboard filter values ({@code GET /api/dashboards/{id}/filters/{filterId}/values}). */
    public static FieldValuesQuery dashboardFilter(long datasetId, long fieldId, String q) {
        return new FieldValuesQuery(QueryEntry.DASHBOARD_FILTER_VALUES, datasetId, fieldId, q, false);
    }

    /** Report parameter option values ({@code GET /api/reports/{id}/parameters/{parameterId}/values}). */
    public static FieldValuesQuery reportParameter(QueryEntry entry, long datasetId, long fieldId, String q,
            boolean genericErrors) {
        if (entry != QueryEntry.REPORT_PREVIEW && entry != QueryEntry.REPORT_PARAMETER_VALUES) {
            throw new IllegalArgumentException("report parameter values requires REPORT_PREVIEW or REPORT_PARAMETER_VALUES");
        }
        return new FieldValuesQuery(entry, datasetId, fieldId, q, genericErrors);
    }
}
