package archfixture.datasource;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Violates rule 2: evicts through an overload with another signature, outside DatasourceService. */
public class SignatureChangedEvictor {
    DatasourcePoolRegistry pools;

    void evict() {
        pools.evict(1L, "changed");
    }
}
