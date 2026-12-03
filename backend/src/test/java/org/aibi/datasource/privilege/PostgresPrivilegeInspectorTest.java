package org.aibi.datasource.privilege;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.junit.jupiter.api.Test;

/**
 * Fail-closed branches of {@link PostgresPrivilegeInspector} (ADR-006 §1, PR #71 review): a failing check
 * statement makes the result {@code UNKNOWN}, or keeps {@code SUPERUSER} if that was already found; versions
 * below 13 are {@code UNKNOWN}. The real statements are covered by {@code PrivilegeMatrixIT}.
 */
class PostgresPrivilegeInspectorTest {

    private static final int PG18 = 180007;
    private static final SQLException DENIED = new SQLException("permission denied", "42501");

    private final List<Script> scripts = new ArrayList<>();

    @Test
    void aFailingFirstStatementIsUnknown() {
        on(sql -> sql.contains("rolname = current_user")).fails();

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).containsExactly(new PrivilegeFinding(Code.CHECK_FAILED,
                "权限检查语句执行失败（SQLSTATE 42501），无法判定账号权限"));
    }

    @Test
    void aFailureAfterNothingWasFoundIsUnknown() {
        plainAccount();
        on(sql -> sql.contains("to_regrole")).returnsNothing();
        on(sql -> sql.contains("has_function_privilege")).fails();

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.CHECK_FAILED);
    }

    @Test
    void aFailureAfterAWriteFindingRaisesItToUnknown() {
        on(sql -> sql.contains("rolname = current_user")).returns(row(Map.of("rolcreatedb", true)));
        on(sql -> sql.contains("'MEMBER') ORDER BY r.rolname")).returnsNothing();
        on(sql -> sql.contains("to_regrole")).returnsNothing();
        on(sql -> sql.contains("has_function_privilege")).fails();

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::code)
                .containsExactly(Code.ROLE_ATTRIBUTE, Code.CHECK_FAILED);
    }

    @Test
    void aFailureAfterASuperuserFindingStaysSuperuser() {
        plainAccount();
        on(sql -> sql.contains("to_regrole")).returnsNames("pg_read_server_files");
        on(sql -> sql.contains("has_function_privilege")).fails();

        PrivilegeReport report = inspect();

        assertThat(report.level()).isEqualTo(PrivilegeLevel.SUPERUSER);
        assertThat(report.findings()).extracting(PrivilegeFinding::code)
                .contains(Code.PREDEFINED_ROLE).last().isEqualTo(Code.CHECK_FAILED);
    }

    @Test
    void versionsBelowPg13AreUnknownWithoutAnyStatement() {
        PrivilegeReport report = new PostgresPrivilegeInspector().inspect(mock(Connection.class), "12.15", 120015);

        assertThat(report.level()).isEqualTo(PrivilegeLevel.UNKNOWN);
        assertThat(report.findings()).extracting(PrivilegeFinding::code).containsExactly(Code.VERSION_UNSUPPORTED);
    }

    // ---- scripted fake connection ---------------------------------------------------------------

    private void plainAccount() {
        on(sql -> sql.contains("rolname = current_user")).returns(row(Map.of()));
        on(sql -> sql.contains("'MEMBER') ORDER BY r.rolname")).returnsNothing();
    }

    private PrivilegeReport inspect() {
        try {
            Connection connection = mock(Connection.class);
            when(connection.createArrayOf(anyString(), any())).thenReturn(mock(Array.class));
            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> statement(invocation.getArgument(0)));
            return new PostgresPrivilegeInspector().inspect(connection, "18.7", PG18);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private PreparedStatement statement(String sql) throws SQLException {
        Script script = scripts.stream().filter(s -> s.matches().test(sql)).findFirst()
                .orElseThrow(() -> new AssertionError("unscripted statement: " + sql));
        PreparedStatement statement = mock(PreparedStatement.class);
        if (script.fails()) {
            when(statement.executeQuery()).thenThrow(DENIED);
        } else {
            ResultSet rs = resultSet(script.rows());
            when(statement.executeQuery()).thenReturn(rs);
        }
        return statement;
    }

    /** A result set over {@code rows}; missing booleans are false, column 1 is the "name" key. */
    private static ResultSet resultSet(List<Map<String, Object>> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        int[] index = {-1};
        when(rs.next()).thenAnswer(i -> ++index[0] < rows.size());
        when(rs.getBoolean(anyString())).thenAnswer(i -> Boolean.TRUE.equals(rows.get(index[0]).get(i.<String>getArgument(0))));
        when(rs.getBoolean(anyInt())).thenReturn(false);
        when(rs.getLong(anyString())).thenReturn(10L);
        when(rs.getString(anyInt())).thenAnswer(i -> (String) rows.get(index[0]).get("name"));
        when(rs.getString(anyString())).thenAnswer(i -> (String) rows.get(index[0]).get(i.<String>getArgument(0)));
        return rs;
    }

    private static List<Map<String, Object>> row(Map<String, Object> values) {
        return List.of(values);
    }

    private ScriptBuilder on(Predicate<String> matches) {
        return new ScriptBuilder(matches);
    }

    private record Script(Predicate<String> matches, boolean fails, List<Map<String, Object>> rows) {
    }

    private final class ScriptBuilder {
        private final Predicate<String> matches;

        ScriptBuilder(Predicate<String> matches) {
            this.matches = matches;
        }

        void fails() {
            scripts.add(new Script(matches, true, List.of()));
        }

        void returns(List<Map<String, Object>> rows) {
            scripts.add(new Script(matches, false, rows));
        }

        void returnsNothing() {
            returns(List.of());
        }

        void returnsNames(String... names) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (String name : names) {
                rows.add(Map.of("name", name));
            }
            returns(rows);
        }
    }
}
