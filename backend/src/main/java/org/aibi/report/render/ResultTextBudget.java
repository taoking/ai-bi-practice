package org.aibi.report.render;

import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

/**
 * Counts the text of {@code TEXT} cells with {@code parts} and of formulas (openapi {@code ReportTooLargeDetails.RESULT_TEXT_LENGTH},
 * 架构 §2.15.4). Every such cell repeats whole parameter values, so a small request could otherwise ask for gigabytes.
 * Add a length before building or placing the text it stands for.
 */
final class ResultTextBudget {

    /** In UTF-16 characters, for the whole report. */
    static final int MAX = 10_000_000;

    private long used;

    /** @throws org.aibi.common.error.ApiException 422 {@code REPORT_TOO_LARGE} when the sum exceeds {@link #MAX} */
    void add(long length) {
        used += length;
        if (used > MAX) {
            throw ReportTooLargeDetails.exception(Limit.RESULT_TEXT_LENGTH, MAX,
                    "插入参数的文字和公式得到的文字合计超过 " + MAX + " 个字符上限，请减少参数取值，或减少插入参数的文字格和这些公式格");
        }
    }
}
