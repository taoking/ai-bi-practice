package org.aibi.auth;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** openapi {@code LoginRequest}. The username is compared ignoring case, the password is not. */
record LoginRequest(
        @NotNull(message = "请输入用户名") @Size(min = 1, max = 32, message = "用户名长度须为 1～32") String username,
        @NotNull(message = "请输入密码") @Size(min = 1, max = 64, message = "密码长度须为 1～64") String password) {

    @Override
    public String toString() {
        return "LoginRequest[username=" + username + ", password=***]";
    }
}
