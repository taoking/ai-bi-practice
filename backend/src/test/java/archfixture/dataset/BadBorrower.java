package archfixture.dataset;

import archfixture.datasource.pool.DatasourcePoolRegistry;
import archfixture.datasource.session.ReadOnlySession;

/** Violates: dataset borrows connections and uses ReadOnlySession. */
public class BadBorrower {
    DatasourcePoolRegistry pools;
    ReadOnlySession session;

    void run() {
        pools.borrow(1L);
    }
}
