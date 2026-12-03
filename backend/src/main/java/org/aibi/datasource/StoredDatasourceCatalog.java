package org.aibi.datasource;

import java.util.Optional;

import org.aibi.datasource.api.DatasourceCatalog;
import org.aibi.datasource.api.DatasourceHandle;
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
}
