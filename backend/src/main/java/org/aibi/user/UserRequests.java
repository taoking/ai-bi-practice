package org.aibi.user;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;

import org.aibi.common.security.Role;
import org.aibi.common.validation.TrimmedLength;

/**
 * Request bodies of {@code /api/users} (openapi {@code UserCreateRequest}, {@code UserUpdateRequest},
 * {@code PasswordResetRequest}). Unknown and read-only fields ({@code id}, {@code username} on update,
 * {@code enabled}, {@code createdAt}, ...) are ignored by Jackson (PRD §2.8).
 */
final class UserRequests {

    static final String USERNAME_MESSAGE = "用户名须为 3～32 位字母、数字、_、.、-";
    static final String DISPLAY_NAME_MESSAGE = "显示名去掉首尾空白后须为 1～64 个字符";

    private UserRequests() {
    }

    record Create(
            @NotNull(message = "请输入用户名") @Pattern(regexp = "^[A-Za-z0-9_.-]{3,32}$", message = USERNAME_MESSAGE)
            String username,
            @NotNull(message = "请输入显示名") @TrimmedLength(max = 64, message = DISPLAY_NAME_MESSAGE)
            String displayName,
            @NotNull(message = "请选择角色") Role role,
            @NotNull(message = "请输入密码") @ValidPassword String password) {

        @Override
        public String toString() {
            return "UserRequests.Create[username=" + username + ", role=" + role + ", password=***]";
        }
    }

    record Update(
            @NotNull(message = "请输入显示名") @TrimmedLength(max = 64, message = DISPLAY_NAME_MESSAGE)
            String displayName,
            @NotNull(message = "请选择角色") Role role,
            @NotNull(message = "缺少版本号") @PositiveOrZero(message = "版本号不能为负数") Long version) {
    }

    record PasswordReset(@NotNull(message = "请输入新密码") @ValidPassword String newPassword) {

        @Override
        public String toString() {
            return "UserRequests.PasswordReset[newPassword=***]";
        }
    }
}
