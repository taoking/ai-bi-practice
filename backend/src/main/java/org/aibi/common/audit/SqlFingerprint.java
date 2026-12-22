package org.aibi.common.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Identifies a SQL text in logs and audit details without revealing it (架构 §2.6.2 step 7, CR-004 §4.1).
 *
 * @param length UTF-16 length
 * @param sha256 first 8 bytes, as 16 lowercase hex characters, of the unsalted SHA-256 over the UTF-8 bytes
 */
public record SqlFingerprint(int length, String sha256) {

    private static final int SHA256_PREFIX_BYTES = 8;

    public static SqlFingerprint of(String sql) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8));
            return new SqlFingerprint(sql.length(), HexFormat.of().formatHex(digest, 0, SHA256_PREFIX_BYTES));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
