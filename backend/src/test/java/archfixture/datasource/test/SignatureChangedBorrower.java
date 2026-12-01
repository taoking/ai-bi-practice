package archfixture.datasource.test;

import java.time.Duration;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Violates rule 2: borrows through an overload with another signature. */
public class SignatureChangedBorrower {
    DatasourcePoolRegistry pools;

    void run() {
        pools.borrow(1L, Duration.ofSeconds(1));
    }
}
