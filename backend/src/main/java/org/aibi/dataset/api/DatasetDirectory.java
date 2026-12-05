package org.aibi.dataset.api;

import java.util.Collection;
import java.util.Map;

/** Looks up saved datasets for other modules (架构 §2.2). Implemented in the dataset module. */
public interface DatasetDirectory {

    /**
     * Names of datasets, one query for all IDs (ADR-005 rule 10: list and detail pages show {@code datasetName}).
     *
     * @return by ID; IDs without a dataset are missing
     */
    Map<Long, String> findNames(Collection<Long> datasetIds);
}
