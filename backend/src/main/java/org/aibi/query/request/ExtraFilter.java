package org.aibi.query.request;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.aibi.query.spec.FilterOperator;

/**
 * An extra WHERE filter supplied alongside a chart spec (Sprint 4 dashboard global filters, 架构 §2.2, §2.6.3).
 *
 * <p>Holds plain contract data only (no IR types). {@code SpecToIr} validates each filter against the chart's dataset
 * using the same R8～R10 / R17 / R18 rules as chart filters (throwing {@link ExtraFilterException} on error) and ANDs
 * it into the query's WHERE clause.
 *
 * @param fieldId      dataset field to filter on
 * @param operator     filter operator
 * @param values       parsed scalar values ({@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean})
 * @param requestIndex tells the dashboard module which part of {@code DashboardChartDataRequest} an
 *                     {@link ExtraFilterException} is about: an index in {@code filterValues} or, from the number of
 *                     filters a dashboard may have on, one of the {@code crossFilters} selections. Unique per request;
 *                     this module only hands it back
 */
public record ExtraFilter(long fieldId, FilterOperator operator, List<Object> values, int requestIndex) {

    public ExtraFilter {
        Objects.requireNonNull(operator, "operator");
        if (requestIndex < 0) {
            throw new IllegalArgumentException("requestIndex must not be negative");
        }
        List<Object> normalized = new ArrayList<>(values == null ? 0 : values.size());
        if (values != null) {
            for (Object v : values) {
                normalized.add(v instanceof Integer i ? Long.valueOf(i) : v);
            }
        }
        values = Collections.unmodifiableList(normalized);
    }
}
