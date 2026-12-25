package org.aibi.report.template;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One problem of a template (openapi {@code ReportProblem}).
 *
 * @param path          JSON path relative to the template as sent; empty for the template itself
 * @param cellId        the cell in question, {@code null} (left out) when there is none
 * @param relatedCellId the other cell it conflicts with, or {@code null}
 * @param sourceId      the source in question, or {@code null}
 * @param message       sent to the client: says what to change, never contains a filter value
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportProblem(String path, String cellId, String relatedCellId, String sourceId,
        ReportInvalidReason reason, String message) {

    public ReportProblem {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(message, "message");
    }

    /** A problem of the whole template, neither of a cell nor of a source. */
    public static ReportProblem ofTemplate(String path, ReportInvalidReason reason, String message) {
        return new ReportProblem(path, null, null, null, reason, message);
    }

    public static ReportProblem ofSource(String path, String sourceId, ReportInvalidReason reason, String message) {
        return new ReportProblem(path, null, null, sourceId, reason, message);
    }
}
