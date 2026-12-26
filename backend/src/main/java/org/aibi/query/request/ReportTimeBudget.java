package org.aibi.query.request;

import java.time.Duration;
import java.util.Objects;

/**
 * What is left of {@code BI_QUERY_TIMEOUT_SECONDS} for one report (架构 §2.6.7): its queries share it, also across
 * datasources. One per rendering, from {@code QueryService.reportTimeBudget()}; not thread-safe.
 */
public final class ReportTimeBudget {

    private Duration remaining;

    public ReportTimeBudget(Duration total) {
        Objects.requireNonNull(total, "total");
        if (!total.isPositive()) {
            throw new IllegalArgumentException("total must be positive");
        }
        this.remaining = total;
    }

    /** Never negative; zero when it is used up. */
    public Duration remaining() {
        return remaining;
    }

    /** Only the query module calls it, for the time from borrowing a connection to giving it back. Spending more than is left leaves zero. */
    public void spend(Duration used) {
        if (used.isNegative()) {
            throw new IllegalArgumentException("used must not be negative");
        }
        remaining = used.compareTo(remaining) < 0 ? remaining.minus(used) : Duration.ZERO;
    }
}
