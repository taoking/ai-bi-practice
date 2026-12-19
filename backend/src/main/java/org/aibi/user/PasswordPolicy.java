package org.aibi.user;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * The password rule of PRD US-05 (openapi {@code Password}): 8-64 characters, at most 72 bytes in UTF-8
 * (BCrypt ignores everything after byte 72), at least one ASCII letter and one ASCII digit.
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 8;
    public static final int MAX_LENGTH = 64;
    public static final int MAX_UTF8_BYTES = 72;

    static final String MESSAGE = "密码须为 8～64 个字符，UTF-8 编码后不超过 72 字节，且至少包含一个字母和一个数字";

    private PasswordPolicy() {
    }

    static boolean exceedsByteLimit(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length > MAX_UTF8_BYTES;
    }

    /**
     * Empty when the password follows the rule, otherwise the reason in Chinese. The reason never contains
     * the password. Length counts characters (code points), not UTF-16 units.
     */
    public static Optional<String> violation(String password) {
        if (password == null) {
            return Optional.of(MESSAGE);
        }
        int length = password.codePointCount(0, password.length());
        if (length < MIN_LENGTH || length > MAX_LENGTH) {
            return Optional.of(MESSAGE);
        }
        if (exceedsByteLimit(password)) {
            return Optional.of(MESSAGE);
        }
        boolean letter = password.chars().anyMatch(c -> (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'));
        boolean digit = password.chars().anyMatch(c -> c >= '0' && c <= '9');
        return letter && digit ? Optional.empty() : Optional.of(MESSAGE);
    }
}
