package org.aibi.query.ir;

import java.util.List;
import java.util.Objects;

/**
 * The query's intermediate representation (ADR-002 rule 4, PRD US-20): immutable, internal to the query module,
 * never part of an HTTP request, response or the contract. Every data endpoint builds one, the policy may rewrite
 * it ({@code QueryPolicy}), and SQL generation turns it into SQL. Column references hold physical columns with
 * their system type, so nothing after this point looks up metadata (ADR-002 rule 5).
 *
 * @param datasourceId the datasource to run on
 * @param filter       the WHERE tree; {@link Condition#none()} for none
 * @param sorts        positions in {@code projection.outputs()}; empty means database order
 * @param limit        row limit; 0 reads no rows (SQL field inference). One more row is fetched to tell whether
 *                     the result was truncated (US-25)
 * @param metric       reserved for v2 metrics, always {@code null} in v1
 */
public record QueryIr(long datasourceId, Source source, Projection projection, Condition filter, List<SortKey> sorts,
        int limit, MetricRef metric) {

    public QueryIr {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(filter, "filter");
        sorts = List.copyOf(sorts);
        if (datasourceId <= 0) {
            throw new IllegalArgumentException("datasourceId must be positive");
        }
        // limit + 1 rows are fetched.
        if (limit < 0 || limit == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("limit out of range: " + limit);
        }
        int outputs = projection.outputs().size();
        for (SortKey sort : sorts) {
            if (sort.output() >= outputs) {
                throw new IllegalArgumentException("sort key " + sort.output() + " beyond the " + outputs + " outputs");
            }
        }
    }

    /** An IR without metric reference. */
    public QueryIr(long datasourceId, Source source, Projection projection, Condition filter, List<SortKey> sorts,
            int limit) {
        this(datasourceId, source, projection, filter, sorts, limit, null);
    }

    /** The same query with {@code condition} added to the filter (AND); for policies such as row-level access. */
    public QueryIr withAddedFilter(Condition condition) {
        return new QueryIr(datasourceId, source, projection, Condition.and(filter, condition), sorts, limit, metric);
    }
}
