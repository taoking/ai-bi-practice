package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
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

    // ---- PR #61: length in code points (like the frontend), plus the 72-byte limit ----------------

    private static final String EMOJI = "\uD83D\uDE00"; // U+1F600: 1 code point, 2 UTF-16 units, 4 UTF-8 bytes

    @Test
    void emojiCountsAsOneCharacterAtTheLowerBound() {
        String eight = "a1" + EMOJI.repeat(6);   // 8 code points, 14 UTF-16 units, 26 bytes
        String seven = "a1" + EMOJI.repeat(5);   // 7 code points but 12 UTF-16 units: String.length() would accept

        assertThat(seven.length()).isGreaterThanOrEqualTo(PasswordPolicy.MIN_LENGTH);
        assertThat(PasswordPolicy.violation(eight)).isEmpty();
        assertThat(PasswordPolicy.violation(seven)).hasValue(PasswordPolicy.MESSAGE);
    }

    @Test
    void emojiCountsAsOneCharacterAtTheUpperBound() {
        String sixtyFour = "a1" + EMOJI.repeat(2) + "x".repeat(60);   // 64 code points, 66 UTF-16 units, 70 bytes
        String sixtyFive = "a1" + EMOJI.repeat(2) + "x".repeat(61);   // 65 code points, 71 bytes

        assertThat(sixtyFour.length()).isGreaterThan(PasswordPolicy.MAX_LENGTH);
        assertThat(PasswordPolicy.violation(sixtyFour)).isEmpty();
        assertThat(PasswordPolicy.violation(sixtyFive)).hasValue(PasswordPolicy.MESSAGE);
    }

    @Test
    void emojiBytesCountTowardsTheBcryptLimit() {
        String seventyTwo = "a1" + EMOJI.repeat(17) + "bc";   // 21 code points, exactly 72 bytes
        String seventyThree = seventyTwo + "d";              // 73 bytes

        assertThat(seventyTwo.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(72);
        assertThat(PasswordPolicy.violation(seventyTwo)).isEmpty();
        assertThat(PasswordPolicy.violation(seventyThree)).hasValue(PasswordPolicy.MESSAGE);
    }
}
