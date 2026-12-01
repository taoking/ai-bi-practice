package org.aibi.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** AES-256-GCM of datasource passwords (PRD US-13, 架构 §2.9). */
class CredentialCipherTest {

    static final String KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";
    static final String OTHER_KEY = "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=";

    final CredentialCipher cipher = CredentialCipher.fromBase64Key(KEY);

    @Test
    void roundTripsUnicodeAndEmptyPasswords() {
        for (String password : new String[] {"reader-pw", "密码😀 with spaces", ""}) {
            assertThat(cipher.decrypt(cipher.encrypt(password))).isEqualTo(password);
        }
    }

    @Test
    void ciphertextHasTheV1FormatAndNoPlaintext() {
        String password = "Plain-Secret-42";

        String stored = cipher.encrypt(password);

        assertThat(stored).startsWith("v1:").doesNotContain(password);
        byte[] raw = Base64.getDecoder().decode(stored.substring(3));
        // nonce 12 + ciphertext (same length as the UTF-8 plaintext) + tag 16
        assertThat(raw).hasSize(12 + password.getBytes(StandardCharsets.UTF_8).length + 16);
        assertThat(new String(raw, StandardCharsets.ISO_8859_1)).doesNotContain(password);
    }

    @Test
    void everyEncryptionUsesAFreshNonce() {
        assertThat(cipher.encrypt("same")).isNotEqualTo(cipher.encrypt("same"));
    }

    @Test
    void anotherKeyCannotDecrypt() {
        String stored = cipher.encrypt("pw");

        assertThatThrownBy(() -> CredentialCipher.fromBase64Key(OTHER_KEY).decrypt(stored))
                .isInstanceOf(CredentialDecryptException.class);
    }

    @Test
    void tamperedOrMalformedCiphertextIsRejected() {
        String stored = cipher.encrypt("pw");
        byte[] raw = Base64.getDecoder().decode(stored.substring(3));
        raw[raw.length - 1] ^= 1;
        String tampered = "v1:" + Base64.getEncoder().encodeToString(raw);

        for (String bad : new String[] {tampered, "v2:" + stored.substring(3), stored.substring(3), "v1:!!!", "v1:AAAA", null}) {
            assertThatThrownBy(() -> cipher.decrypt(bad)).isInstanceOf(CredentialDecryptException.class);
        }
    }

    @Test
    void surroundingWhiteSpaceOfTheKeyIsIgnored() {
        String stored = cipher.encrypt("pw");

        assertThat(CredentialCipher.fromBase64Key(" " + KEY + "\n").decrypt(stored)).isEqualTo("pw");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void missingKeyNamesTheVariable(String key) {
        assertThatThrownBy(() -> CredentialCipher.fromBase64Key(key))
                .isInstanceOf(CredentialCipher.InvalidEncryptionKeyException.class)
                .hasMessageContaining("BI_ENCRYPTION_KEY");
        assertThatThrownBy(() -> CredentialCipher.fromBase64Key(null))
                .isInstanceOf(CredentialCipher.InvalidEncryptionKeyException.class);
    }

    /** 31 and 33 bytes, 16 bytes (AES-128), not Base64 at all, URL-safe alphabet. */
    @ParameterizedTest
    @ValueSource(strings = {
        "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZQ==",
        "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWZn",
        "MDEyMzQ1Njc4OWFiY2RlZg==",
        "not base64 at all!",
        "_-EyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="})
    void malformedKeyIsRejectedWithoutEchoingIt(String key) {
        assertThatThrownBy(() -> CredentialCipher.fromBase64Key(key))
                .isInstanceOf(CredentialCipher.InvalidEncryptionKeyException.class)
                .hasMessage("BI_ENCRYPTION_KEY 必须是 32 字节密钥的 Base64")
                .hasNoCause();
    }

    @Test
    void toStringHidesTheKey() {
        assertThat(cipher.toString()).doesNotContain(KEY).contains("***");
    }
}
