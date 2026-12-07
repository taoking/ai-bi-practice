package org.aibi.query.request;

/**
 * What a data endpoint asks {@code QueryService} for (架构 §2.6.1). Sealed: the implementations are the entries,
 * added as their endpoints arrive.
 */
public sealed interface QueryRequest
        permits TablePreviewQuery, DatasetPreviewQuery, ChartQuery, FieldValuesQuery, SqlDryRunQuery,
        SqlFieldInferenceQuery {

    /** The entry this request belongs to; {@code QueryContext.entry()} must match it. */
    QueryEntry entry();
}
