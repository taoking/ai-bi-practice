package org.aibi.report.template;

import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of {@code REPORT_TOO_LARGE} (openapi {@code ReportTooLargeDetails}).
 *
 * @param max      the limit as it is now
 * @param sourceId only for {@link Limit#QUERY_ROWS}, else {@code null} (left out)
 * @param row      1-based, else {@code null} (left out): of the result for {@link Limit#CELL_TEXT_LENGTH}; of the uploaded
 *                 file, hidden rows counted, for the rows, columns and cells of an import
 * @param column   as {@code row}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportTooLargeDetails(Limit limit, long max, String sourceId, Integer row, Integer column) {

    /** Same values as {@code limit} in openapi.yaml. */
    public enum Limit {
        TEMPLATE_BYTES, TEMPLATE_ROWS, TEMPLATE_COLUMNS, TEMPLATE_CELLS, QUERIES, QUERY_ROWS, RESULT_CELLS,
        RESULT_COLUMNS, RESULT_TEXT_LENGTH, CELL_TEXT_LENGTH, SQL_TEXT_LENGTH
    }

    public ReportTooLargeDetails {
        Objects.requireNonNull(limit, "limit");
    }

    public ReportTooLargeDetails(Limit limit, long max, String sourceId) {
        this(limit, max, sourceId, null, null);
    }

    /** 422 {@code REPORT_TOO_LARGE} without a specific source. */
    public static ApiException exception(Limit limit, long max, String message) {
        return exception(limit, max, null, message);
    }

    /** 422 {@code REPORT_TOO_LARGE}, optionally naming the source ({@link Limit#QUERY_ROWS}). */
    public static ApiException exception(Limit limit, long max, String sourceId, String message) {
        return new ApiException(ErrorCode.REPORT_TOO_LARGE, message, new ReportTooLargeDetails(limit, max, sourceId));
    }

    /** 422 {@code REPORT_TOO_LARGE} for an uploaded file, at the cell that was too much. */
    public static ApiException exception(Limit limit, long max, int row, int column, String message) {
        return new ApiException(ErrorCode.REPORT_TOO_LARGE, message,
                new ReportTooLargeDetails(limit, max, null, row, column));
    }

    /** 422 {@code REPORT_TOO_LARGE} for the text of one result cell ({@link Limit#CELL_TEXT_LENGTH}). */
    public static ApiException cellTextLength(int max, int row, int column) {
        return new ApiException(ErrorCode.REPORT_TOO_LARGE,
                "结果第 " + row + " 行第 " + column + " 列的文字超过 Excel 单格 " + max + " 个字符的上限，请缩短内容后再导出",
                new ReportTooLargeDetails(Limit.CELL_TEXT_LENGTH, max, null, row, column));
    }
}
