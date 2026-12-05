package org.aibi.datasource;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
import org.aibi.datasource.api.DatasourceSummary;
import org.springframework.stereotype.Component;

/** {@link DatasourceCatalog} on the {@code datasource} table: the stored target without the password ciphertext. */
@Component
class StoredDatasourceCatalog implements DatasourceCatalog {

    private final DatasourceQueries queries;

    StoredDatasourceCatalog(DatasourceQueries queries) {
        this.queries = queries;
    }

    @Override
    public Optional<DatasourceHandle> find(long datasourceId) {
        return queries.findTarget(datasourceId)
                .map(t -> new DatasourceHandle(t.datasourceId(), t.kind(), t.timezone(), t.identity()));
    }

    @Override
    public Map<Long, DatasourceSummary> findSummaries(Collection<Long> datasourceIds) {
        return queries.findSummaries(datasourceIds);
    }
}
