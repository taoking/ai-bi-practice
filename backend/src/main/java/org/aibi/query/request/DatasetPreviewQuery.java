package org.aibi.query.request;

/**
 * Dataset preview (PRD US-32, openapi {@code previewDataset}): the first {@link RowLimits#PREVIEW} rows of a dataset's
 * visible fields, labelled with their display names, in database order (no sort).
 */
public record DatasetPreviewQuery(long datasetId) implements QueryRequest {

    @Override
    public QueryEntry entry() {
        return QueryEntry.DATASET_PREVIEW;
    }
}
