package archfixture.datasource;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Allowed: the one evict caller. */
public class DatasourceService {
    DatasourcePoolRegistry pools;

    void afterUpdate() {
        pools.evict(1L);
    }
}
