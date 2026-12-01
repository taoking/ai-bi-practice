package archfixture.datasource.pool;

import java.time.Duration;

public class DatasourcePoolRegistry {
    public Object borrow(long datasourceId) {
        return null;
    }

    /** A changed signature must still be covered by rule 2. */
    public Object borrow(long datasourceId, Duration wait) {
        return null;
    }

    public void evict(long datasourceId) {
    }

    /** A changed signature must still be covered by rule 2. */
    public void evict(long datasourceId, String reason) {
    }
}
