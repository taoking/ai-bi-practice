package org.aibi.chart;

import java.util.List;

import tools.jackson.databind.JsonNode;

/**
 * Narrow adapter between the {@code chart} module and {@code query}'s chart spec validator (#142, 架构 §2.6.1).
 *
 * <p>Stage 1 uses {@link BasicChartSpecValidator} so {@code org.aibi.query.*} stays untouched while #142 is developed
 * in parallel. Stage 2 replaces the implementation with a delegation to {@code QueryService.validateSpec(JsonNode)}.
 */
interface ChartSpecValidator {

    /**
     * Validates and normalises a raw {@code ChartSpec} JSON payload.
     *
     * @throws org.aibi.common.error.ApiException with {@code ErrorCode.CHART_SPEC_INVALID} (422) and
     *         {@link ChartSpecInvalidDetails} when invalid
     */
    ValidatedChartSpec validate(JsonNode rawSpec);

    /** Validated fields required to persist {@code chart} and {@code chart_field_usage}. */
    record ValidatedChartSpec(
            int specVersion,
            ChartType chartType,
            long datasetId,
            ChartSpecJson normalizedSpec,
            List<Long> referencedFieldIds) {

        public ValidatedChartSpec {
            referencedFieldIds = List.copyOf(referencedFieldIds);
        }
    }
}
