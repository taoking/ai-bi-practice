package org.aibi.report;

import java.util.List;
import java.util.Map;

import org.aibi.common.validation.CodePointLength;
import org.aibi.common.validation.TrimmedLength;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/**
 * Request bodies of {@code /api/reports} (openapi {@code ReportCreateRequest}, {@code ReportUpdateRequest}).
 *
 * <p>{@code template} stays a raw {@link JsonNode}: mistakes in it are 422 {@code REPORT_INVALID}, not 400, and unknown
 * fields in it are refused (架构 §2.15.1). Unknown fields next to it, such as {@code visibility}, are ignored.
 */
final class ReportRequests {

    private static final String NAME_MESSAGE = "名称去掉首尾空白后须为 1～64 个字符";
    private static final String DESCRIPTION_MESSAGE = "描述不能超过 500 个字符";
    private static final String NO_NUL = "[^\\x00]*";
    private static final String NUL_MESSAGE = "不能包含 NUL 字符";
    private static final String TEMPLATE_MESSAGE = "缺少报表模板";

    private static final int MAX_VISIBLE_USERS = 500;

    private ReportRequests() {
    }

    /** openapi {@code ReportCreateRequest}. */
    record Create(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = TEMPLATE_MESSAGE) JsonNode template) {
    }

    /** openapi {@code ReportUpdateRequest}: PUT replaces name, description ({@code null} clears it) and template. */
    record Update(
            @NotNull(message = "请输入名称") @TrimmedLength(max = 64, message = NAME_MESSAGE) String name,
            @CodePointLength(max = 500, message = DESCRIPTION_MESSAGE) @Pattern(regexp = NO_NUL, message = NUL_MESSAGE)
            String description,
            @NotNull(message = TEMPLATE_MESSAGE) JsonNode template,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    /** openapi {@code ReportPreviewRequest}: template with optional parameter values. */
    record Preview(
            @NotNull(message = TEMPLATE_MESSAGE) JsonNode template,
            Map<String, JsonNode> parameters) {
    }

    /** openapi {@code ReportRenderRequest}: optional parameter values ({@code {}} when there are none). */
    record Render(Map<String, JsonNode> parameters) {
    }

    /**
     * openapi {@code ReportVisibilityUpdateRequest}.
     *
     * @param userIds the complete list, not a change to it; saved for every visibility
     * @param version the version of the report
     */
    record VisibilityUpdate(
            @NotNull(message = "请选择可见范围") ReportVisibility visibility,
            @NotNull(message = "缺少可见名单") @Size(max = MAX_VISIBLE_USERS, message = "最多指定 500 个用户")
            List<@NotNull(message = "用户 ID 不能为空") @Positive(message = "用户 ID 必须是正整数") Long> userIds,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    /** openapi {@code ReportVisibilityActionRequest}: publish or unpublish with optimistic lock version. */
    record VisibilityAction(
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }
}
