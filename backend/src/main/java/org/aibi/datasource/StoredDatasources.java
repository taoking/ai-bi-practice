package org.aibi.datasource;

import java.util.Optional;

import org.aibi.datasource.connect.ConnectionSpecLookup;
import org.aibi.datasource.connect.StoredTarget;
import org.springframework.stereotype.Component;

/**
 * {@link ConnectionSpecLookup} on the {@code datasource} table: the stored target with the password still
 * encrypted. Used by the connection test (editing with the stored password, US-11) and by the pools (US-14).
 */
@Component
class StoredDatasources implements ConnectionSpecLookup {

    private final DatasourceQueries queries;

    StoredDatasources(DatasourceQueries queries) {
        this.queries = queries;
    }

    @Override
    public Optional<StoredTarget> find(long datasourceId) {
        return queries.findTarget(datasourceId);
    }
}
