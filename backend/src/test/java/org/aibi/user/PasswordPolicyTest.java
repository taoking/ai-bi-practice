package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** PRD US-05 password rule (also applied to {@code BI_ADMIN_PASSWORD}, US-01). */
class PasswordPolicyTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "abcdefg1",                                                           // 8, the minimum
        "Admin-pass-1",
        "1234567a",
        "密码密码密码abc1",                                                    // 10 characters, 22 bytes
        "a1234567890123456789012345678901234567890123456789012345678901b"    // 64 characters
    })
    void accepts(String password) {
        assertThat(PasswordPolicy.violation(password)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "abcdef1",                                                            // 7 characters
        "a12345678901234567890123456789012345678901234567890123456789012bc",  // 65 characters
        "abcdefgh",                                                           // no digit
        "12345678",                                                           // no letter
        "密码密码密码密码1",                                                   // no ASCII letter
        "ａｂｃｄ１２３４",                                                     // full-width letters and digits
        "密码密码密码密码密码密码密码密码密码密码密码密码a1"                       // 26 characters, 74 bytes
    })
    void rejects(String password) {
        assertThat(PasswordPolicy.violation(password)).hasValue(PasswordPolicy.MESSAGE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Secret-pw-123"})
    void messageNeverContainsThePassword(String password) {
        assertThat(PasswordPolicy.violation(password + "\u0000".repeat(80))).hasValueSatisfying(
                message -> assertThat(message).doesNotContain(password));
    }
}
