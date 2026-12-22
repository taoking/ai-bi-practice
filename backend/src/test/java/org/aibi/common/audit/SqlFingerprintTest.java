package org.aibi.common.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class SqlFingerprintTest {

    /** Expected values computed outside Java: {@code printf '%s' "$sql" | shasum -a 256 | cut -c1-16}. */
    static Stream<Arguments> vectors() {
        return Stream.of(
                Arguments.of("", 0, "e3b0c44298fc1c14"),
                Arguments.of("abc", 3, "ba7816bf8f01cfea"),
                Arguments.of("SELECT 1", 8, "e004ebd5b5532a4b"),
                Arguments.of("SELECT id,\n  amount\nFROM orders", 31, "9125da3e816e352a"),
                Arguments.of("SELECT '华东' AS region", 21, "bd7bc1dda0ff38b6"),
                // One code point, two UTF-16 units.
                Arguments.of("SELECT '\uD83D\uDE00'", 11, "1c25786ab6efd026"));
    }

    @ParameterizedTest
    @MethodSource("vectors")
    void matchesTheFixedVectors(String sql, int length, String sha256) {
        assertThat(SqlFingerprint.of(sql)).isEqualTo(new SqlFingerprint(length, sha256));
    }
}
