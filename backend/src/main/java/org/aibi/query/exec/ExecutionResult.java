package org.aibi.query.exec;

import java.util.List;

/**
 * Rows read by {@link QueryExecutor}.
 *
 * @param rows      at most {@code limit} rows, cells in output order; cells may be {@code null}
 * @param truncated the database had at least one more row (US-25)
 */
public record ExecutionResult(List<List<Object>> rows, boolean truncated) {
}
