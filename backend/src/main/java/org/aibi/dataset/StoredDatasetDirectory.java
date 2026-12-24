package org.aibi.dataset;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

import org.aibi.common.security.CurrentUser;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.datasource.api.DatasourceAccess;
import org.springframework.stereotype.Component;

/** {@link DatasetDirectory} on the {@code dataset} table. */
@Component
class StoredDatasetDirectory implements DatasetDirectory {

    private final DatasetQueries queries;
    private final DatasourceAccess access;

    StoredDatasetDirectory(DatasetQueries queries, DatasourceAccess access) {
        this.queries = queries;
        this.access = access;
    }

    @Override
    public Map<Long, String> findNames(Collection<Long> datasetIds) {
        return queries.findNames(datasetIds);
    }

    @Override
    public void requireUsable(CurrentUser user, long datasetId) {
        access.requireUsable(user, queries.findDatasourceId(datasetId).orElseThrow(DatasetService::notFound));
    }

    @Override
    public Set<Long> findUsable(CurrentUser user, Collection<Long> datasetIds) {
        return datasetIds.isEmpty() ? Set.of() : queries.findUsable(datasetIds, access.usable(user));
    }

    @Override
    public Set<Long> findIdsByDatasource(long datasourceId) {
        return queries.findIdsByDatasource(datasourceId);
    }
}
