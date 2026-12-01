package archfixture.datasource.test;

import java.util.function.LongFunction;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Violates rule 2: borrows through a method reference instead of a call. */
public class BorrowByReference {
    DatasourcePoolRegistry pools;

    LongFunction<Object> borrower() {
        return pools::borrow;
    }
}
