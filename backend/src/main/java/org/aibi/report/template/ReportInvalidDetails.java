package org.aibi.report.template;

import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;

/**
 * {@code details} of {@code REPORT_INVALID} (openapi {@code ReportInvalidDetails}): the problems of the first step that
 * found any, at most {@value #MAX_PROBLEMS}; those without a cell first, then by row and column of the cell.
 */
public record ReportInvalidDetails(List<ReportProblem> problems) {

    public static final int MAX_PROBLEMS = 50;

    public ReportInvalidDetails {
        if (problems.isEmpty()) {
            throw new IllegalArgumentException("no problems");
        }
        problems = List.copyOf(problems.size() > MAX_PROBLEMS ? problems.subList(0, MAX_PROBLEMS) : problems);
    }

    /** 422 {@code REPORT_INVALID} with the message of the first problem. */
    public static ApiException exception(List<ReportProblem> problems) {
        return new ApiException(ErrorCode.REPORT_INVALID, problems.getFirst().message(),
                new ReportInvalidDetails(problems));
    }

    /** The same for one problem found by a failed statement. */
    public static ApiException exception(ReportProblem problem, Throwable cause) {
        return new ApiException(ErrorCode.REPORT_INVALID, problem.message(), new ReportInvalidDetails(List.of(problem)),
                Map.of(), cause);
    }
}
