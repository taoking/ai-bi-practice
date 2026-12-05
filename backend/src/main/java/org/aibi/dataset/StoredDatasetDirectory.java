package org.aibi.dataset;

import java.util.Collection;
import java.util.Map;

import org.aibi.dataset.api.DatasetDirectory;
import org.springframework.stereotype.Component;

/** {@link DatasetDirectory} on the {@code dataset} table. */
@Component
class StoredDatasetDirectory implements DatasetDirectory {

    private final DatasetQueries queries;

    StoredDatasetDirectory(DatasetQueries queries) {
        this.queries = queries;
    }

    @Override
    public Map<Long, String> findNames(Collection<Long> datasetIds) {
        return queries.findNames(datasetIds);
    }
}
