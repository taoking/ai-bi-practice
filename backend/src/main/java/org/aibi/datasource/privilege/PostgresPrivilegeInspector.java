package org.aibi.datasource.privilege;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.privilege.PrivilegeFinding.Code;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The PostgreSQL read-only check of ADR-006 §1. Table privileges are checked against a whitelist: any
 * table privilege other than {@code SELECT} counts as write access. All statements are constant SQL with
 * the role, function and privilege names as constants or bind values, never user input.
 */
@Component
public class PostgresPrivilegeInspector implements PrivilegeInspector {

    private static final Logger log = LoggerFactory.getLogger(PostgresPrivilegeInspector.class);

    /** PostgreSQL 13 (ADR-006 §1). */
    static final int MIN_VERSION_NUM = 130000;
    static final int MAINTAIN_VERSION_NUM = 170000;

    /** Membership in these predefined roles is as dangerous as a superuser (server files and programs). */
    static final List<String> SUPERUSER_ROLES = List.of(
            "pg_read_server_files", "pg_write_server_files", "pg_execute_server_program");
    /** Predefined roles that can write data or disturb the server. Missing ones are skipped (to_regrole). */
    static final List<String> WRITABLE_ROLES = List.of(
            "pg_write_all_data", "pg_maintain", "pg_signal_backend", "pg_checkpoint");

    /**
     * Functions of the high-risk reference list (ADR-006 §4 rule 7) that are not executable by PUBLIC by
     * default, with every signature PG 18 has (checked against {@code pg_proc.proacl} of postgres:18.7).
     * These read or write arbitrary server files. Signatures missing on a server version are skipped
     * (to_regprocedure); the {@code pg_file_*} ones only exist with the adminpack extension (PG 16 and older).
     */
    static final List<String> SUPERUSER_FUNCTIONS = List.of(
            "pg_read_file(text)", "pg_read_file(text,boolean)", "pg_read_file(text,bigint,bigint)",
            "pg_read_file(text,bigint,bigint,boolean)",
            "pg_read_binary_file(text)", "pg_read_binary_file(text,boolean)", "pg_read_binary_file(text,bigint,bigint)",
            "pg_read_binary_file(text,bigint,bigint,boolean)",
            "pg_stat_file(text)", "pg_stat_file(text,boolean)",
            "pg_ls_dir(text)", "pg_ls_dir(text,boolean,boolean)",
            "lo_import(text)", "lo_import(text,oid)", "lo_export(oid,text)",
            "pg_file_write(text,text,boolean)", "pg_file_sync(text)", "pg_file_rename(text,text)",
            "pg_file_rename(text,text,text)", "pg_file_unlink(text)", "pg_logdir_ls()");
    /**
     * The rest of the reference list that PUBLIC cannot execute by default: fixed server directories and
     * server control. {@code pg_logical_emit_message} is in the reference list but executable by PUBLIC
     * in PG 18, so it would flag every account and is left out.
     */
    static final List<String> WRITABLE_FUNCTIONS = List.of(
            "pg_ls_logdir()", "pg_ls_waldir()", "pg_ls_archive_statusdir()", "pg_ls_summariesdir()",
            "pg_ls_tmpdir()", "pg_ls_tmpdir(oid)", "pg_ls_logicalsnapdir()", "pg_ls_logicalmapdir()",
            "pg_ls_replslotdir(text)",
            "pg_reload_conf()", "pg_rotate_logfile()", "pg_promote(boolean,integer)", "pg_switch_wal()",
            "pg_create_restore_point(text)");

    static final List<String> TABLE_PRIVILEGES = List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER");
    static final List<String> COLUMN_PRIVILEGES = List.of("INSERT", "UPDATE", "REFERENCES");

    /** User schemas: everything except pg_catalog, information_schema, pg_toast* and pg_temp_* (ADR-006 §1 rule 4). */
    private static final String USER_SCHEMA = "n.nspname NOT IN ('pg_catalog', 'information_schema')"
            + " AND n.nspname NOT LIKE 'pg\\_toast%' AND n.nspname NOT LIKE 'pg\\_temp\\_%'";
    private static final String TABLE_KINDS = "c.relkind IN ('r', 'p', 'v', 'm', 'f')";

    private static final Map<String, String> ROLE_ATTRIBUTES = attributeMessages();

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.POSTGRESQL;
    }

    @Override
    public PrivilegeReport inspect(Connection connection, int serverVersionNum) {
        PrivilegeReport.Builder report = new PrivilegeReport.Builder();
        if (serverVersionNum < MIN_VERSION_NUM) {
            report.add(PrivilegeLevel.UNKNOWN, Code.VERSION_UNSUPPORTED,
                    "数据库版本低于支持的最低版本 PostgreSQL 13，无法判定账号权限");
            return report.build();
        }
        try {
            if (roleAttributes(connection, report)) {
                // A superuser passes every privilege check; listing them would only bury the cause.
                return report.build();
            }
            predefinedRoles(connection, report, SUPERUSER_ROLES, PrivilegeLevel.SUPERUSER);
            predefinedRoles(connection, report, WRITABLE_ROLES, PrivilegeLevel.WRITABLE);
            functions(connection, report, SUPERUSER_FUNCTIONS, PrivilegeLevel.SUPERUSER);
            functions(connection, report, WRITABLE_FUNCTIONS, PrivilegeLevel.WRITABLE);
            databaseCreate(connection, report);
            schemaCreate(connection, report);
            List<String> tablePrivileges = new ArrayList<>(TABLE_PRIVILEGES);
            if (serverVersionNum >= MAINTAIN_VERSION_NUM) {
                tablePrivileges.add("MAINTAIN");
            }
            tables(connection, report, tablePrivileges);
            columns(connection, report);
            sequences(connection, report);
        } catch (SQLException e) {
            // Fail closed (ADR-006 §1): the transaction is aborted now, so stop here.
            log.info("privilege check failed (SQLSTATE {})", e.getSQLState());
            PrivilegeLevel level = report.level() == PrivilegeLevel.SUPERUSER ? PrivilegeLevel.SUPERUSER : PrivilegeLevel.UNKNOWN;
            report.add(level, Code.CHECK_FAILED,
                    "权限检查语句执行失败（SQLSTATE " + e.getSQLState() + "），无法判定账号权限");
        }
        return report.build();
    }

    /** @return whether the account is a superuser */
    private static boolean roleAttributes(Connection connection, PrivilegeReport.Builder report) throws SQLException {
        String sql = "SELECT rolsuper, rolcreatedb, rolcreaterole, rolreplication, rolbypassrls"
                + " FROM pg_roles WHERE rolname = current_user";
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            if (!rs.next()) {
                throw new SQLException("current_user not found in pg_roles", "42704");
            }
            if (rs.getBoolean("rolsuper")) {
                report.add(PrivilegeLevel.SUPERUSER, Code.ROLE_ATTRIBUTE, ROLE_ATTRIBUTES.get("rolsuper"));
                return true;
            }
            for (Map.Entry<String, String> attribute : ROLE_ATTRIBUTES.entrySet()) {
                if (!attribute.getKey().equals("rolsuper") && rs.getBoolean(attribute.getKey())) {
                    report.add(PrivilegeLevel.WRITABLE, Code.ROLE_ATTRIBUTE, attribute.getValue());
                }
            }
            return false;
        }
    }

    private static void predefinedRoles(Connection connection, PrivilegeReport.Builder report, List<String> roles,
            PrivilegeLevel level) throws SQLException {
        // CASE keeps pg_has_role away from roles this server version does not have.
        String sql = "SELECT r.name FROM unnest(?::text[]) WITH ORDINALITY AS r(name, ord)"
                + " WHERE CASE WHEN to_regrole(r.name) IS NULL THEN false"
                + " ELSE pg_has_role(current_user, to_regrole(r.name)::oid, 'MEMBER') END ORDER BY r.ord";
        for (String role : names(connection, sql, roles)) {
            report.add(level, Code.PREDEFINED_ROLE, "账号属于预定义角色 " + role);
        }
    }

    private static void functions(Connection connection, PrivilegeReport.Builder report, List<String> signatures,
            PrivilegeLevel level) throws SQLException {
        String sql = "SELECT f.sig FROM unnest(?::text[]) WITH ORDINALITY AS f(sig, ord)"
                + " WHERE CASE WHEN to_regprocedure(f.sig) IS NULL THEN false"
                + " ELSE has_function_privilege(current_user, to_regprocedure(f.sig)::oid, 'EXECUTE') END ORDER BY f.ord";
        for (String signature : names(connection, sql, signatures)) {
            report.add(level, Code.FUNCTION_EXECUTE, "账号可以执行函数 " + signature);
        }
    }

    private static void databaseCreate(Connection connection, PrivilegeReport.Builder report) throws SQLException {
        String sql = "SELECT current_database() WHERE has_database_privilege(current_database(), 'CREATE')";
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet rs = statement.executeQuery()) {
            if (rs.next()) {
                report.add(PrivilegeLevel.WRITABLE, Code.DATABASE_CREATE,
                        "对数据库 " + rs.getString(1) + " 有 CREATE 权限（可以建 schema）");
            }
        }
    }

    private static void schemaCreate(Connection connection, PrivilegeReport.Builder report) throws SQLException {
        String sql = "SELECT n.nspname FROM pg_namespace n WHERE " + USER_SCHEMA
                + " AND has_schema_privilege(n.oid, 'CREATE') ORDER BY n.nspname LIMIT ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, report.remaining());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    report.add(PrivilegeLevel.WRITABLE, Code.SCHEMA_CREATE,
                            "对 schema " + rs.getString(1) + " 有 CREATE 权限（可以建表和函数）");
                }
            }
        }
    }

    private static void tables(Connection connection, PrivilegeReport.Builder report, List<String> privileges)
            throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT n.nspname, c.relname");
        for (String privilege : privileges) {
            sql.append(", has_table_privilege(c.oid, '").append(privilege).append("')");
        }
        sql.append(" FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE ").append(TABLE_KINDS)
                .append(" AND ").append(USER_SCHEMA)
                .append(" AND has_table_privilege(c.oid, '").append(String.join(", ", privileges)).append("')")
                .append(" ORDER BY n.nspname, c.relname LIMIT ?");
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setInt(1, report.remaining());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    List<String> held = held(rs, privileges);
                    report.add(PrivilegeLevel.WRITABLE, Code.TABLE_WRITE,
                            "对 " + rs.getString(1) + "." + rs.getString(2) + " 有 " + String.join("、", held) + " 权限");
                }
            }
        }
    }

    /** Column-level grants the table-level check above does not show. */
    private static void columns(Connection connection, PrivilegeReport.Builder report) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT n.nspname, c.relname");
        List<String> conditions = new ArrayList<>();
        for (String privilege : COLUMN_PRIVILEGES) {
            String condition = "(has_any_column_privilege(c.oid, '" + privilege + "') AND NOT has_table_privilege(c.oid, '"
                    + privilege + "'))";
            sql.append(", ").append(condition);
            conditions.add(condition);
        }
        sql.append(" FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE ").append(TABLE_KINDS)
                .append(" AND ").append(USER_SCHEMA)
                .append(" AND has_any_column_privilege(c.oid, '").append(String.join(", ", COLUMN_PRIVILEGES)).append("')")
                .append(" AND (").append(String.join(" OR ", conditions)).append(")")
                .append(" ORDER BY n.nspname, c.relname LIMIT ?");
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setInt(1, report.remaining());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    List<String> held = held(rs, COLUMN_PRIVILEGES);
                    report.add(PrivilegeLevel.WRITABLE, Code.COLUMN_WRITE,
                            "对 " + rs.getString(1) + "." + rs.getString(2) + " 的部分列有 " + String.join("、", held) + " 权限");
                }
            }
        }
    }

    private static void sequences(Connection connection, PrivilegeReport.Builder report) throws SQLException {
        String sql = "SELECT n.nspname, c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                // WHERE conditions run in any order; CASE keeps has_sequence_privilege off other relations
                // (it raises 42809 "is not a sequence").
                + " WHERE c.relkind = 'S' AND " + USER_SCHEMA
                + " AND CASE WHEN c.relkind = 'S' THEN has_sequence_privilege(c.oid, 'UPDATE') ELSE false END"
                + " ORDER BY n.nspname, c.relname LIMIT ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, report.remaining());
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    report.add(PrivilegeLevel.WRITABLE, Code.SEQUENCE_UPDATE,
                            "对序列 " + rs.getString(1) + "." + rs.getString(2) + " 有 UPDATE 权限（可以改序列值）");
                }
            }
        }
    }

    /** Runs {@code sql} with {@code values} bound as a text array and returns the first column. */
    private static List<String> names(Connection connection, String sql, List<String> values) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            Array array = connection.createArrayOf("text", values.toArray());
            try {
                statement.setArray(1, array);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        result.add(rs.getString(1));
                    }
                }
            } finally {
                array.free();
            }
        }
        return result;
    }

    /** Names of the privileges whose boolean columns (from column 3 on) are true. */
    private static List<String> held(ResultSet rs, List<String> privileges) throws SQLException {
        List<String> held = new ArrayList<>();
        for (int i = 0; i < privileges.size(); i++) {
            if (rs.getBoolean(3 + i)) {
                held.add(privileges.get(i));
            }
        }
        return held;
    }

    private static Map<String, String> attributeMessages() {
        Map<String, String> messages = new LinkedHashMap<>();
        messages.put("rolsuper", "账号是超级用户（SUPERUSER）");
        messages.put("rolcreatedb", "账号有 CREATEDB 属性（可以建库）");
        messages.put("rolcreaterole", "账号有 CREATEROLE 属性（可以建角色、改权限）");
        messages.put("rolreplication", "账号有 REPLICATION 属性（可以做流复制）");
        messages.put("rolbypassrls", "账号有 BYPASSRLS 属性（可以绕过行级安全策略读数据）");
        return messages;
    }
}
