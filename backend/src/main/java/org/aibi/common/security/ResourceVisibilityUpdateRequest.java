package org.aibi.common.security;

import java.util.List;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * openapi {@code ResourceVisibilityUpdateRequest}, for charts and dashboards.
 *
 * @param userIds the complete list, not a change to it; empty takes everybody off it. Duplicates are for
 *                {@link VisibilityUserIds#requireUnique}, after the version check
 * @param version the version of the chart or dashboard
 */
public record ResourceVisibilityUpdateRequest(
        @NotNull(message = "请选择可见范围") ResourceVisibility visibility,
        @NotNull(message = "缺少可见名单")
        @Size(max = VisibilityUserIds.MAX, message = "最多指定 500 个用户")
        List<@NotNull(message = "用户 ID 不能为空") @Positive(message = "用户 ID 必须是正整数") Long> userIds,
        @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
}
