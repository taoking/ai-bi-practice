package org.aibi.datasource.connect;

import java.util.List;
import java.util.Objects;

import org.aibi.common.crypto.CredentialCipher;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.springframework.stereotype.Component;

/**
 * The only place that decrypts a stored datasource password (架构 §2.7.6, §2.9; PRD US-10, US-11, #73).
 *
 * <p>"Empty password = keep the stored one" holds only while the connection target is unchanged. Otherwise an
 * administrator could point the datasource at a server of their own and receive the stored password in the
 * authentication handshake. So: compare first (type, host, port, database, username, character by character,
 * no normalization), then decrypt; a changed target with an empty password is 400 {@code REENTRY_REQUIRED}
 * before anything is decrypted or connected.
 */
@Component
public class StoredPasswords {

    /** PRD US-10 / US-11; names the type too, because the connection test also compares it (PR #75 review). */
    public static final String REENTRY_MESSAGE = "类型、主机、端口、库名或用户名已改变，请重新输入密码";

    private final CredentialCipher cipher;

    public StoredPasswords(CredentialCipher cipher) {
        this.cipher = cipher;
    }

    /** {@code null} or {@code ""} means "keep the stored password" (openapi {@code DatasourceUpdateRequest}). */
    public static boolean isEmpty(String password) {
        return password == null || password.isEmpty();
    }

    /**
     * Step 1-3 of 架构 §2.7.6 without decrypting: passes when a password was given, or when the requested target
     * equals the stored one exactly.
     *
     * @param requested the effective target of the request: a missing port already replaced by the type's default
     * @throws ValidationFailedException 400 {@code VALIDATION_FAILED}, {@code password} / {@code REENTRY_REQUIRED}
     */
    public void requireSameTargetOrPassword(StoredTarget stored, DatabaseKind requestedKind, ConnectionIdentity requested,
            String requestedPassword) {
        if (!isEmpty(requestedPassword)) {
            return;
        }
        if (!sameTarget(stored, requestedKind, requested)) {
            throw new ValidationFailedException(List.of(
                    new FieldErrorItem("password", FieldErrorItem.REENTRY_REQUIRED, REENTRY_MESSAGE)));
        }
    }

    /**
     * 架构 §2.7.6 {@code resolvePassword}: the password to connect to {@code requested} with. A given password is
     * returned as is; an empty one means the stored password, allowed only for the unchanged target.
     *
     * @throws ValidationFailedException 400 {@code REENTRY_REQUIRED}, before any decryption
     * @throws org.aibi.common.crypto.CredentialDecryptException 500 {@code CREDENTIAL_DECRYPT_FAILED}
     */
    public String resolvePassword(StoredTarget stored, DatabaseKind requestedKind, ConnectionIdentity requested,
            String requestedPassword) {
        requireSameTargetOrPassword(stored, requestedKind, requested, requestedPassword);
        if (!isEmpty(requestedPassword)) {
            return requestedPassword;
        }
        return cipher.decrypt(stored.passwordCiphertext());
    }

    /** The stored target with its own password, for a pool of exactly that target (US-14). */
    public ConnectionSpec specOf(StoredTarget stored) {
        ConnectionIdentity identity = stored.identity();
        return new ConnectionSpec(stored.kind(), identity.host(), identity.port(), identity.database(),
                identity.username(), cipher.decrypt(stored.passwordCiphertext()), stored.timezone());
    }

    /** Plain {@code equals}: no case folding, trimming, DNS or localhost / 127.0.0.1 normalization (PRD US-10). */
    static boolean sameTarget(StoredTarget stored, DatabaseKind kind, ConnectionIdentity requested) {
        ConnectionIdentity current = stored.identity();
        return stored.kind() == kind
                && Objects.equals(current.host(), requested.host())
                && current.port() == requested.port()
                && Objects.equals(current.database(), requested.database())
                && Objects.equals(current.username(), requested.username());
    }
}
