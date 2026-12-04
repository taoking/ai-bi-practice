package org.aibi.datasource.metadata;

import java.sql.SQLTimeoutException;
import java.time.Duration;

/**
 * The end of a sync's time budget (PRD US-16: 120 seconds by default). Measured with {@link System#nanoTime()}, not
 * the application clock: tests move that clock to make a run stale, which must not time out the run itself.
 */
record Deadline(long endNanos, Duration budget) {

    static Deadline after(Duration budget) {
        return new Deadline(System.nanoTime() + budget.toNanos(), budget);
    }

    /** Time left, or zero. */
    Duration remaining() {
        long left = endNanos - System.nanoTime();
        return left <= 0 ? Duration.ZERO : Duration.ofNanos(left);
    }

    /** Time left for the next statement; throws once the budget is used up. */
    Duration require() throws SQLTimeoutException {
        Duration left = remaining();
        if (left.isZero()) {
            throw new SQLTimeoutException("metadata sync ran past its " + budget.toSeconds() + " s budget");
        }
        return left;
    }
}
