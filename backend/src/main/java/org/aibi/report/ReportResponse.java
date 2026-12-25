package org.aibi.report;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

/**
 * openapi {@code Report}. Everybody who can see the report gets it, so there is nothing of the template in it: no
 * sources, fields or filter values (CR-008 §7.2). {@code description} is {@code null} when there is none.
 */
record ReportResponse(
        long id,
        String name,
        String description,
        ReportVisibility visibility,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static ReportResponse from(Report report, String ownerName) {
        return new ReportResponse(report.id(), report.name(), report.description(), report.visibility(),
                report.ownerId(), ownerName == null ? "" : ownerName, report.version(), report.createdAt(),
                report.updatedAt());
    }

    /** openapi {@code ReportSummary}: a list item. */
    record Summary(
            long id,
            String name,
            String description,
            ReportVisibility visibility,
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(ReportQueries.SummaryRow row, String ownerName) {
            return new Summary(row.id(), row.name(), row.description(), row.visibility(), row.ownerId(),
                    ownerName == null ? "" : ownerName, row.version(), row.createdAt(), row.updatedAt());
        }
    }

    /** openapi {@code ReportTemplateDetail}: for the designer, only for the owner and ADMINs. */
    record TemplateDetail(long id, String name, String description, long version, JsonNode template) {

        static TemplateDetail from(Report report) {
            return new TemplateDetail(report.id(), report.name(), report.description(), report.version(),
                    report.template().value());
        }
    }
}
