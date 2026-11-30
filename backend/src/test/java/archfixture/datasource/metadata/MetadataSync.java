package archfixture.datasource.metadata;

import archfixture.datasource.pool.DatasourcePoolRegistry;
import archfixture.datasource.session.ReadOnlySession;

/** Allowed: metadata sync borrows connections and uses ReadOnlySession. */
public class MetadataSync {
    DatasourcePoolRegistry pools;
    ReadOnlySession session;

    void sync() {
        pools.borrow(1L);
    }
}
