package org.aibi.query.request;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A whole report whose SQL is to be shown (架构 §2.6.8): unlike running it, all of its datasources at once, because one
 * source that may not be shown refuses the others too.
 *
 * @param datasources what would run, in that order; empty when no cell needs a query. Their budgets are not used
 * @param datasetIds  of every source of the template, also of those that no cell uses and that are not in
 *                    {@code datasources}: they count for who may see the SQL. Not those that only offer parameter values
 */
public record ReportSqlQuery(List<ReportSourcesQuery> datasources, Set<Long> datasetIds) {

    public ReportSqlQuery {
        datasources = List.copyOf(datasources);
        datasetIds = Collections.unmodifiableSet(new LinkedHashSet<>(datasetIds));
        Set<String> keys = new HashSet<>();
        for (ReportSourcesQuery datasource : datasources) {
            for (ReportSourcesQuery.SourceQuery source : datasource.sources()) {
                if (!datasetIds.contains(source.query().datasetId())) {
                    throw new IllegalArgumentException("the dataset of source " + source.key() + " is not in datasetIds");
                }
                if (!keys.add(source.key())) {
                    throw new IllegalArgumentException("duplicate source " + source.key());
                }
            }
        }
    }
}
