package org.aibi.common.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts datasource passwords for the metadata database (PRD US-13, 架构 §2.9): AES-256-GCM with a random
 * 12-byte nonce per encryption, a 128-bit tag and the fixed AAD {@value #AAD_TEXT}. The stored form is
 * {@code v1:} + Base64(nonce ‖ ciphertext ‖ tag); the prefix leaves room for key rotation (not in v1).
 *
 * <p>The key comes from {@code BI_ENCRYPTION_KEY}, the standard Base64 of 32 random bytes
 * ({@code openssl rand -base64 32}). Neither the key nor a plaintext ever appears in a message or in
 * {@link #toString()}.
 */
public final class CredentialCipher {

    static final String PREFIX = "v1:";
    static final String AAD_TEXT = "bi:datasource-password:v1";
    static final int KEY_BYTES = 32;
    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;

    /** Startup failure for a missing key; names the variable, never a value. */
    public static final String MISSING_KEY_MESSAGE =
            "必须设置环境变量 BI_ENCRYPTION_KEY（32 字节密钥的 Base64，可用 openssl rand -base64 32 生成）";
    /** Startup failure for a malformed key (架构 §2.9); never includes the value. */
    public static final String INVALID_KEY_MESSAGE = "BI_ENCRYPTION_KEY 必须是 32 字节密钥的 Base64";

    private static final byte[] AAD = AAD_TEXT.getBytes(StandardCharsets.US_ASCII);
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final SecretKey key;
    private final SecureRandom random;

    private CredentialCipher(byte[] key, SecureRandom random) {
        this.key = new SecretKeySpec(key, "AES");
        this.random = random;
    }

    /**
     * @param base64Key the value of {@code BI_ENCRYPTION_KEY}; surrounding white space is ignored
     * @throws InvalidEncryptionKeyException when it is missing, not Base64, or not 32 bytes long
     */
    public static CredentialCipher fromBase64Key(String base64Key) {
        if (base64Key == null || base64Key.isBlank()) {
            throw new InvalidEncryptionKeyException(MISSING_KEY_MESSAGE);
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64Key.strip());
        } catch (IllegalArgumentException e) {
            // The decoder's message quotes the offending character; drop it together with the cause.
            throw new InvalidEncryptionKeyException(INVALID_KEY_MESSAGE);
        }
        try {
            if (key.length != KEY_BYTES) {
                throw new InvalidEncryptionKeyException(INVALID_KEY_MESSAGE);
            }
            return new CredentialCipher(key, new SecureRandom());
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Encrypts a password; every call uses a fresh nonce, so equal passwords give different ciphertexts. */
    public String encrypt(String plaintext) {
        Objects.requireNonNull(plaintext, "plaintext");
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(AAD);
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = ByteBuffer.allocate(nonce.length + sealed.length).put(nonce).put(sealed).array();
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is always available", e);
        }
    }

    /**
     * @throws CredentialDecryptException when the text is not in the {@code v1:} format or does not
     *         authenticate with this key (another key, or damaged data)
     */
    public String decrypt(String ciphertext) {
        if (ciphertext == null || !ciphertext.startsWith(PREFIX)) {
            throw new CredentialDecryptException("unknown ciphertext format", null);
        }
        byte[] data;
        try {
            data = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new CredentialDecryptException("ciphertext is not Base64", null);
        }
        if (data.length < NONCE_BYTES + TAG_BITS / 8) {
            throw new CredentialDecryptException("ciphertext too short", null);
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, data, 0, NONCE_BYTES));
            cipher.updateAAD(AAD);
            byte[] plain = cipher.doFinal(data, NONCE_BYTES, data.length - NONCE_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new CredentialDecryptException("ciphertext does not authenticate with the configured key", e);
        }
    }

    @Override
    public String toString() {
        return "CredentialCipher[AES-256-GCM, key=***]";
    }

    /** {@code BI_ENCRYPTION_KEY} is missing or malformed: the application must not start (PRD US-13). */
    public static final class InvalidEncryptionKeyException extends IllegalStateException {

        InvalidEncryptionKeyException(String message) {
            super(message);
        }
    }
}
