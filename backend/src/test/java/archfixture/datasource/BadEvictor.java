package archfixture.datasource;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Violates rule 2: evict outside DatasourceService. */
public class BadEvictor {
    DatasourcePoolRegistry pools;

    void evict() {
        pools.evict(1L);
    }
}
