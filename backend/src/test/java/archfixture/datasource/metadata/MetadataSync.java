package archfixture.datasource.metadata;

import java.time.Duration;

import archfixture.datasource.pool.DatasourcePoolRegistry;
import archfixture.datasource.session.ReadOnlySession;

/** Allowed: metadata sync borrows connections (with either signature) and uses ReadOnlySession. */
public class MetadataSync {
    DatasourcePoolRegistry pools;
    ReadOnlySession session;

    void sync() {
        pools.borrow(1L);
        pools.borrow(1L, Duration.ofSeconds(1));
    }
}
