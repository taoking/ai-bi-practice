package org.aibi.datasource.privilege;

import java.sql.Connection;

import org.aibi.datasource.api.DatabaseKind;

/**
 * Read-only check of the connected account (US-12, ADR-006 §1, 架构 §2.7.5). Runs on the connection test's
 * temporary connection, inside {@code ReadOnlySession}.
 */
public interface PrivilegeInspector {

    DatabaseKind kind();

    /**
     * Never throws for a failing check statement: the result is then {@code UNKNOWN} with a
     * {@code CHECK_FAILED} finding (fail-closed), or {@code SUPERUSER} if that was already found.
     *
     * @param serverVersion the server's own version text, e.g. {@code 18.7} ({@code server_version}) or
     *        {@code 8.4.13} / {@code 11.4.2-MariaDB} (MySQL {@code VERSION()}); may be {@code null}
     * @param serverVersionNum e.g. {@code 180007} for PG 18.7 ({@code server_version_num})
     */
    PrivilegeReport inspect(Connection connection, String serverVersion, int serverVersionNum);
}
