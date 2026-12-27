package org.aibi.query.sql.ast;

import java.util.List;
import java.util.Objects;

/**
 * A statement that tells which groups of several columns are equal to the database (架构 §2.6.7):
 *
 * <pre>{@code
 * SELECT src, local_no, DENSE_RANK() OVER (ORDER BY v)
 * FROM (SELECT 0 AS src, v, DENSE_RANK() OVER (ORDER BY v) AS local_no FROM (SELECT <column> AS v ... GROUP BY <column>)
 *       UNION ALL SELECT 1, ...)
 * ORDER BY src, local_no LIMIT <limit>
 * }</pre>
 *
 * A row for each group of each column: the position of the column (from 0), the number of the group within the column,
 * as {@link Expr.DenseRank} gives it in a statement of its own, and its number among those of all columns.
 *
 * @param direction of the numbers; nulls are last
 * @param asText    compare the columns as plain texts instead of by their own types. The numbers within a column do not
 *                  change
 */
public record KeyMatch(List<KeyColumn> keys, OrderItem.Direction direction, boolean asText, int limit) {

    public KeyMatch {
        keys = List.copyOf(keys);
        Objects.requireNonNull(direction, "direction");
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("no keys");
        }
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
    }
}
