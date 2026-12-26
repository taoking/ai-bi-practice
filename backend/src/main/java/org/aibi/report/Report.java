package org.aibi.report;

import java.time.Instant;

import org.aibi.common.security.OwnedResource;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The report aggregate root, table {@code report} (数据模型 §3.15). What the template uses is in the derived tables
 * {@code report_dataset} and {@code report_field_usage}, see {@link ReportUsageWriter}.
 *
 * @param templateVersion {@code templateVersion} of the template, to find old ones with SQL
 * @param ownerId         the creator, never changes (PRD US-07)
 * @param version         {@code null} for a new report; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("report")
record Report(
        @Id Long id,
        String name,
        String description,
        ReportVisibility visibility,
        int templateVersion,
        ReportTemplateJson template,
        long ownerId,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) implements OwnedResource {

    /** A new report, always unpublished (US-97). */
    static Report create(String name, String description, int templateVersion, ReportTemplateJson template,
            long ownerId, Instant now) {
        return new Report(null, name, description, ReportVisibility.UNPUBLISHED, templateVersion, template, ownerId,
                null, now, now);
    }

    /** Name, description and template replaced (PUT), with the request's version. The visibility stays. */
    Report withChanges(String newName, String newDescription, int newTemplateVersion, ReportTemplateJson newTemplate,
            long requestVersion, Instant now) {
        return new Report(id, newName, newDescription, visibility, newTemplateVersion, newTemplate, ownerId,
                requestVersion, createdAt, now);
    }

    /** Visibility changed by publish/unpublish, with the request's version. Name, description and template stay. */
    Report withVisibility(ReportVisibility newVisibility, long requestVersion, Instant now) {
        return new Report(id, name, description, newVisibility, templateVersion, template, ownerId,
                requestVersion, createdAt, now);
    }
}
