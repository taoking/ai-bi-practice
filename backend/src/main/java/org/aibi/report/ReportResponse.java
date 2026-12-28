package org.aibi.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.databind.JsonNode;

/**
 * openapi {@code Report}. Everybody who can see the report gets it, so there is nothing of the template in it: no
 * sources, fields, optionSource dataset/field IDs or filter values (CR-008 §7.2). {@code description} is {@code null}
 * when there is none.
 *
 * @param visibleUserCount left out of the JSON when {@code null}, see {@link ReportAccess#seesUserCount}
 */
record ReportResponse(
        long id,
        String name,
        String description,
        ReportVisibility visibility,
        List<ParameterSummary> parameters,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static ReportResponse from(Report report, String ownerName, Integer visibleUserCount) {
        return new ReportResponse(report.id(), report.name(), report.description(), report.visibility(),
                extractParameters(report.template().value()), visibleUserCount, report.ownerId(),
                ownerName == null ? "" : ownerName, report.version(), report.createdAt(), report.updatedAt());
    }

    /** Extracts parameter bar summaries from the stored template JSON without exposing optionSource IDs. */
    private static List<ParameterSummary> extractParameters(JsonNode templateNode) {
        JsonNode paramsNode = templateNode == null ? null : templateNode.get("parameters");
        if (paramsNode == null || !paramsNode.isArray() || paramsNode.isEmpty()) {
            return List.of();
        }
        List<ParameterSummary> result = new ArrayList<>(paramsNode.size());
        for (JsonNode p : paramsNode) {
            if (!p.isObject()) {
                continue;
            }
            String id = p.path("id").asString("");
            String name = p.path("name").asString("");
            ParameterType type = parseEnum(p.get("type"), ParameterType.class);
            if (type == null) {
                continue;
            }
            ParameterValueType valueType = null;
            if (type == ParameterType.SINGLE_SELECT || type == ParameterType.MULTI_SELECT) {
                valueType = parseEnum(p.get("valueType"), ParameterValueType.class);
                if (valueType == null) {
                    valueType = ParameterValueType.STRING;
                }
            }
            boolean required = p.path("required").asBoolean(false);
            boolean hasOptions = p.has("optionSource") && p.get("optionSource").isObject();
            JsonNode defaultValue = p.has("defaultValue") && p.get("defaultValue").isObject()
                    ? p.get("defaultValue") : null;
            result.add(new ParameterSummary(id, name, type, valueType, required, hasOptions, defaultValue));
        }
        return List.copyOf(result);
    }

    private static <E extends Enum<E>> E parseEnum(JsonNode node, Class<E> enumType) {
        if (node == null || !node.isString()) {
            return null;
        }
        for (E constant : enumType.getEnumConstants()) {
            if (constant.name().equals(node.asString())) {
                return constant;
            }
        }
        return null;
    }

    /** openapi {@code ReportParameterSummary}: parameter bar metadata without optionSource dataset/field IDs. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ParameterSummary(
            String id,
            String name,
            ParameterType type,
            ParameterValueType valueType,
            boolean required,
            boolean hasOptions,
            JsonNode defaultValue) {
    }

    /** openapi {@code ReportSummary}: a list item. */
    record Summary(
            long id,
            String name,
            String description,
            ReportVisibility visibility,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(ReportQueries.SummaryRow row, String ownerName, Integer visibleUserCount) {
            return new Summary(row.id(), row.name(), row.description(), row.visibility(), visibleUserCount,
                    row.ownerId(), ownerName == null ? "" : ownerName, row.version(), row.createdAt(), row.updatedAt());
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
