package org.aibi.chart;

import java.util.List;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.dataset.api.DatasetDirectory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Stage 1 {@link ChartSpecValidator} keeping {@code org.aibi.query.*} untouched until #142 lands on {@code main}.
 * Checks R1 ({@code specVersion}), root structure / {@code chartType} / {@code datasetId} (R2, rejecting Sprint 4
 * {@code PIE}), dataset existence (R3) and extracts referenced field IDs for {@code chart_field_usage}. Stage 2 swaps
 * this bean for a delegation to {@code QueryService.validateSpec(JsonNode)}.
 */
@Component
class BasicChartSpecValidator implements ChartSpecValidator {

    static final int SUPPORTED_SPEC_VERSION = 1;

    private final DatasetDirectory datasets;

    BasicChartSpecValidator(DatasetDirectory datasets) {
        this.datasets = datasets;
    }

    @Override
    public ValidatedChartSpec validate(JsonNode rawSpec) {
        if (rawSpec == null || !rawSpec.isObject()) {
            throw invalid("", ChartSpecInvalidDetails.INVALID_STRUCTURE, "图表配置必须是 JSON 对象");
        }
        // R1 vs R2: missing specVersion is INVALID_STRUCTURE; present but not integer 1 is SPEC_VERSION_UNSUPPORTED.
        if (!rawSpec.has("specVersion")) {
            throw invalid("specVersion", ChartSpecInvalidDetails.INVALID_STRUCTURE, "缺少规格版本");
        }
        JsonNode versionNode = rawSpec.get("specVersion");
        if (versionNode == null || !versionNode.isIntegralNumber() || !versionNode.canConvertToInt()
                || versionNode.asInt() != SUPPORTED_SPEC_VERSION) {
            throw invalid("specVersion", ChartSpecInvalidDetails.SPEC_VERSION_UNSUPPORTED, "不支持的图表规格版本");
        }

        ChartType chartType = parseChartType(rawSpec.get("chartType"));
        long datasetId = parseDatasetId(rawSpec.get("datasetId"));

        // R3: dataset must exist
        if (!datasets.findNames(List.of(datasetId)).containsKey(datasetId)) {
            throw invalid("datasetId", ChartSpecInvalidDetails.DATASET_NOT_FOUND, "引用的数据集不存在");
        }

        List<Long> fieldIds = ChartFieldUsageWriter.extractFieldIds(rawSpec);
        return new ValidatedChartSpec(SUPPORTED_SPEC_VERSION, chartType, datasetId,
                new ChartSpecJson(rawSpec.deepCopy()), fieldIds);
    }

    private static ChartType parseChartType(JsonNode node) {
        if (node == null || !node.isString()) {
            throw invalid("chartType", ChartSpecInvalidDetails.INVALID_STRUCTURE, "图表类型不合法");
        }
        ChartType type;
        try {
            type = ChartType.valueOf(node.asString());
        } catch (IllegalArgumentException e) {
            throw invalid("chartType", ChartSpecInvalidDetails.INVALID_STRUCTURE, "不支持的图表类型");
        }
        // openapi ChartType: PIE is cut tier 1 (Sprint 4); before then reject as INVALID_STRUCTURE.
        if (type == ChartType.PIE) {
            throw invalid("chartType", ChartSpecInvalidDetails.INVALID_STRUCTURE, "当前版本暂不支持饼图");
        }
        return type;
    }

    private static long parseDatasetId(JsonNode node) {
        if (node == null || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid("datasetId", ChartSpecInvalidDetails.INVALID_STRUCTURE, "数据集 ID 必须是正整数");
        }
        long id = node.asLong();
        if (id <= 0) {
            throw invalid("datasetId", ChartSpecInvalidDetails.INVALID_STRUCTURE, "数据集 ID 必须是正整数");
        }
        return id;
    }

    private static ApiException invalid(String path, String reason, String message) {
        return new ApiException(ErrorCode.CHART_SPEC_INVALID, message, new ChartSpecInvalidDetails(path, reason));
    }
}
