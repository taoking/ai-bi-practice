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
     * @param serverVersionNum e.g. {@code 180007} for PG 18.7 ({@code server_version_num})
     */
    PrivilegeReport inspect(Connection connection, int serverVersionNum);
}
