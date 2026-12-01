package org.aibi.datasource.connect;

import java.time.ZoneId;
import java.util.Objects;

import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Where a saved datasource points, as stored in the metadata database, with the password still encrypted
 * (架构 §2.7.6). Compare first, decrypt later: only {@link StoredPasswords} turns the ciphertext into a password.
 *
 * @param passwordCiphertext {@code datasource.password_ciphertext} ({@code v1:...}, 架构 §2.9); never logged
 */
public record StoredTarget(long datasourceId, DatabaseKind kind, ConnectionIdentity identity, String passwordCiphertext,
        ZoneId timezone) {

    public StoredTarget {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(passwordCiphertext, "passwordCiphertext");
        Objects.requireNonNull(timezone, "timezone");
    }

    @Override
    public String toString() {
        return "StoredTarget[datasourceId=" + datasourceId + ", kind=" + kind + ", identity=" + identity
                + ", passwordCiphertext=***, timezone=" + timezone + "]";
    }
}
