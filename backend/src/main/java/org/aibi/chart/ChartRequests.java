package org.aibi.chart;

import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import tools.jackson.databind.JsonNode;

/**
 * Request bodies of {@code /api/charts} (openapi {@code ChartCreateRequest}, {@code ChartUpdateRequest},
 * {@code ChartPreviewRequest}).
 *
 * <p>{@code spec} is kept as raw {@link JsonNode} so spec structure and type errors reach the spec validator and return
 * 422 {@code CHART_SPEC_INVALID} with {@code details.path} instead of failing Jackson binding as 400 (架构 §2.6.2).
 * Unknown and read-only fields ({@code id}, {@code ownerId}, {@code createdAt}, ...) are ignored by Jackson (PRD §2.8).
 */
final class ChartRequests {

    static final String NAME_MESSAGE = "名称去掉首尾空白后须为 1～64 个字符";
    static final String DESCRIPTION_MESSAGE = "描述不能超过 500 个字符";
    static final String NO_NUL = "[^\\x00]*";
    static final String NUL_MESSAGE = "不能包含 NUL 字符";

    private ChartRequests() {
    }

    /** openapi {@code ChartCreateRequest}. */
    record Create(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = "缺少图表配置") JsonNode spec) {
    }

    /** openapi {@code ChartUpdateRequest}: PUT replaces name, description ({@code null} clears it) and spec. */
    record Update(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = "缺少图表配置") JsonNode spec,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    /** openapi {@code ChartPreviewRequest}: live ad-hoc query for the chart editor (PRD US-49). */
    record Preview(@NotNull(message = "缺少图表配置") JsonNode spec) {
    }
}
