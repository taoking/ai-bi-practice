package org.aibi.report.render;

import java.util.function.LongConsumer;

import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

/**
 * Counts the SQL and the bind values of a report whose SQL is shown (openapi {@code ReportTooLargeDetails.SQL_TEXT_LENGTH},
 * 架构 §2.6.8). Every filter repeats all values of its parameter, so a small request could otherwise ask for hundreds of
 * megabytes. In memory the values are shared: it is enough to add every statement before the answer is written.
 */
final class SqlTextBudget implements LongConsumer {

    /** In UTF-16 characters, for the whole report. */
    static final int MAX = 1_000_000;

    private long used;

    /** @throws org.aibi.common.error.ApiException 422 {@code REPORT_TOO_LARGE} when the sum exceeds {@link #MAX} */
    @Override
    public void accept(long length) {
        used += length;
        if (used > MAX) {
            throw ReportTooLargeDetails.exception(Limit.SQL_TEXT_LENGTH, MAX,
                    "SQL 和参数值太长，合计最多 1,000,000 个字符，不能显示。请减少多选参数选中的值，或减少筛选条件");
        }
    }
}
