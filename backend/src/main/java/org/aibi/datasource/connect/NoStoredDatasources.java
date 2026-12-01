package org.aibi.datasource.connect;

import java.util.Optional;

import org.springframework.stereotype.Component;

/**
 * Placeholder until #34 adds the datasource table: no datasource exists yet, so every ID is unknown.
 * #34 replaces this class with the real {@link ConnectionSpecLookup}.
 */
@Component
class NoStoredDatasources implements ConnectionSpecLookup {

    @Override
    public Optional<ConnectionSpec> find(long datasourceId) {
        return Optional.empty();
    }
}
