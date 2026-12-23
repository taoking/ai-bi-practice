package org.aibi.datasource.access;

import java.util.List;

import org.aibi.datasource.api.DatasourceAccessMode;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * openapi {@code DatasourceAccessUpdateRequest}.
 *
 * @param userIds the complete list, not a change to it; empty removes every grant
 * @param version the version of the datasource
 */
record DatasourceAccessUpdateRequest(
        @NotNull(message = "请选择使用范围") DatasourceAccessMode accessMode,
        @NotNull(message = "缺少授权名单") @Size(max = MAX_USERS, message = "最多授权给 500 个用户")
        List<@NotNull(message = "用户 ID 不能为空") @Positive(message = "用户 ID 必须是正整数") Long> userIds,
        @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {

    static final int MAX_USERS = 500;
}
