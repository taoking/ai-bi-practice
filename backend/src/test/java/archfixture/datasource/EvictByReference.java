package archfixture.datasource;

import java.util.function.LongConsumer;

import archfixture.datasource.pool.DatasourcePoolRegistry;

/** Violates rule 2: evicts through a method reference, outside DatasourceService. */
public class EvictByReference {
    DatasourcePoolRegistry pools;

    LongConsumer evictor() {
        return pools::evict;
    }
}
