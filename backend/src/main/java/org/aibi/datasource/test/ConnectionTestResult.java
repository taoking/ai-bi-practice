package org.aibi.datasource.test;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

import org.aibi.datasource.api.ConnectionFailureReason;
import org.aibi.datasource.privilege.PrivilegeReport;

/**
 * Result of a connection test (openapi {@code ConnectionTestResult}, US-11). On success it carries the
 * server version and the read-only check; on failure the reason and a Chinese message without the password.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConnectionTestResult(boolean success, String serverVersion, PrivilegeReport privilege, Failure failure) {

    public record Failure(ConnectionFailureReason reason, String message) {
    }

    public static ConnectionTestResult succeeded(String serverVersion, PrivilegeReport privilege) {
        return new ConnectionTestResult(true, Objects.requireNonNull(serverVersion), Objects.requireNonNull(privilege), null);
    }

    public static ConnectionTestResult failed(ConnectionFailureReason reason, String message) {
        return new ConnectionTestResult(false, null, null, new Failure(reason, message));
    }
}
