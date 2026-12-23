package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 架构 §1.2 "元数据库账号": the backend, and Flyway with it, runs as a non-superuser that owns the
 * database. The application starts against such an account and applies every migration; a migration
 * that needs superuser rights fails. Catches migrations that only work because Testcontainers
 * connects as a superuser by default (e.g. {@code CREATE EXTENSION} of an untrusted extension).
 */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class MigrationAsNonSuperuserIT {

    private static final String APP_USER = "bi_app";
    /** Quotes on purpose: the role is created with format('%L') like the initdb script. */
    private static final String APP_PASSWORD = "app-pw'with\"quotes";

    private static final PostgreSQLContainer METADB = startWithAppRole();

    @DynamicPropertySource
    static void metadbAsAppUser(DynamicPropertyRegistry registry) {
        registry.add("BI_DB_URL", METADB::getJdbcUrl);
        registry.add("BI_DB_USERNAME", () -> APP_USER);
        registry.add("BI_DB_PASSWORD", () -> APP_PASSWORD);
        registry.add("BI_ADMIN_USERNAME", () -> TestcontainersConfig.ADMIN_USERNAME);
        registry.add("BI_ADMIN_PASSWORD", () -> TestcontainersConfig.ADMIN_PASSWORD);
        registry.add("BI_ENCRYPTION_KEY", () -> TestcontainersConfig.ENCRYPTION_KEY);
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    Flyway flyway;

    @Test
    void applicationConnectsAsTheNonSuperuserAppAccount() {
        Map<String, Object> role = jdbc.queryForMap(
                "SELECT current_user AS name, rolsuper, rolcreaterole, rolcreatedb, rolreplication, rolbypassrls "
                        + "FROM pg_roles WHERE rolname = current_user");

        assertThat(role).containsEntry("name", APP_USER)
                .containsEntry("rolsuper", false)
                .containsEntry("rolcreaterole", false)
                .containsEntry("rolcreatedb", false)
                .containsEntry("rolreplication", false)
                .containsEntry("rolbypassrls", false);
    }

    /** 架构 §2.11: the startup self-check reports the account before Flyway runs, without a warning here. */
    @Test
    void startupSelfCheckLogsTheNonSuperuserAccount(CapturedOutput output) {
        String log = output.getAll();
        assertThat(log).contains("metadb role=" + APP_USER + " superuser=false")
                .doesNotContain("metadb connection uses a superuser");
    }

    @Test
    void everyMigrationWasAppliedByTheAppAccount() {
        assertThat(jdbc.queryForObject(
                "SELECT tableowner FROM pg_tables WHERE schemaname = 'public' AND tablename = 'flyway_schema_history'",
                String.class)).isEqualTo(APP_USER);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE NOT success", Integer.class)).isZero();
        assertThat(flyway.info().pending()).isEmpty();
        assertThat(flyway.info().applied()).allSatisfy(migration ->
                assertThat(migration.getState().isFailed()).isFalse());
    }

    /** 数据模型 §1.1, §2 rule 8, §7.1: all 14 domain tables and named indexes exist after V1～V10. */
    @Test
    void allFourteenTablesAndUniqueIndexesExistAfterV10() {
        java.util.List<String> tables = jdbc.queryForList("""
                SELECT tablename FROM pg_tables
                 WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                 ORDER BY tablename""", String.class);
        assertThat(tables).containsExactly(
                "app_user",
                "audit_log",
                "chart",
                "chart_field_usage",
                "dashboard",
                "dashboard_chart",
                "dashboard_filter_usage",
                "dataset",
                "dataset_field",
                "datasource",
                "datasource_grant",
                "datasource_sync",
                "source_column",
                "source_table");

        java.util.List<String> uniqueIndexes = jdbc.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND indexdef LIKE 'CREATE UNIQUE INDEX%'
                 ORDER BY indexname""", String.class);
        assertThat(uniqueIndexes).contains(
                "uq_app_user_username_lower",
                "uq_datasource_name_lower",
                "uq_source_table_name",
                "uq_source_column_name",
                "uq_dataset_field_column",
                "uq_dataset_field_dataset_id_id");

        java.util.List<String> dashboardIndexes = jdbc.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public'
                   AND tablename IN ('dashboard', 'dashboard_chart', 'dashboard_filter_usage')
                 ORDER BY indexname""", String.class);
        assertThat(dashboardIndexes)
                .contains("ix_dashboard_owner_id", "ix_dashboard_chart_chart_id",
                        "ix_dashboard_filter_usage_field", "ix_dashboard_filter_usage_field_id")
                .doesNotContain("ix_dashboard_filter_usage_dataset_id");

        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename = 'audit_log'
                 ORDER BY indexname""", String.class))
                .containsExactly("ix_audit_log_occurred_at", "ix_audit_log_target", "pk_audit_log");
        // No foreign key: audit rows outlive the users and resources they name (数据模型 §3.13).
        assertThat(jdbc.queryForList("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid = 'audit_log'::regclass AND contype IN ('c', 'f', 'p', 'u')
                 ORDER BY conname""", String.class))
                .containsExactly("ck_audit_log_action", "ck_audit_log_actor", "ck_audit_log_actor_type",
                        "ck_audit_log_target", "pk_audit_log");

        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename = 'datasource_grant'
                 ORDER BY indexname""", String.class))
                .containsExactly("ix_datasource_grant_user_id", "pk_datasource_grant");
        // None on granted_by_id: a grant outlives the administrator who gave it (数据模型 §3.14).
        assertThat(jdbc.queryForList("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid = 'datasource_grant'::regclass AND contype IN ('c', 'f', 'p', 'u')
                 ORDER BY conname""", String.class))
                .containsExactly("fk_datasource_grant_datasource_id", "fk_datasource_grant_user_id",
                        "pk_datasource_grant");
    }

    /** V9 opens the constraint to pivot tables and nothing else (数据模型 §7.2). */
    @Test
    void chartTypeConstraintAllowsPivotAfterV9() {
        String definition = jdbc.queryForObject(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                        + "WHERE conname = 'ck_chart_type' AND conrelid = 'public.chart'::regclass", String.class);
        assertThat(java.util.regex.Pattern.compile("'(\\w+)'").matcher(definition).results().map(r -> r.group(1)))
                .containsExactly("TABLE", "BAR", "LINE", "KPI", "PIE", "PIVOT");
    }

    /**
     * Upgrading from v1.3.0 (V9) with data: datasources stay open to all editors. Also what v1.3.0 needs of V10 when the
     * application is rolled back to it: it creates datasources without naming the new column (CR-007 §10.3).
     */
    @Test
    void v10KeepsExistingDatasourcesOpenAndGrantsFollowTheirUserAndDatasource() {
        String schema = "upgrade_probe";
        org.flywaydb.core.api.configuration.FluentConfiguration probe = Flyway.configure()
                .dataSource(METADB.getJdbcUrl(), APP_USER, APP_PASSWORD).schemas(schema);
        probe.target("9").load().migrate();
        long admin = insertUser(schema, "admin", "ADMIN");
        long editor = insertUser(schema, "editor", "EDITOR");
        long other = insertUser(schema, "other", "EDITOR");
        long existing = insertDatasource(schema, "existing", admin);
        Map<String, Object> before = jdbc.queryForMap("SELECT * FROM upgrade_probe.datasource WHERE id = ?", existing);

        assertThat(probe.target("10").load().migrate().migrationsExecuted).isEqualTo(1);

        Map<String, Object> after = jdbc.queryForMap("SELECT * FROM upgrade_probe.datasource WHERE id = ?", existing);
        assertThat(after).containsEntry("access_mode", "ALL_EDITORS").containsAllEntriesOf(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_probe.datasource_grant", Long.class)).isZero();
        long rolledBack = insertDatasource(schema, "by v1.3.0", editor);
        assertThat(jdbc.queryForObject("SELECT access_mode FROM upgrade_probe.datasource WHERE id = ?", String.class,
                rolledBack)).isEqualTo("ALL_EDITORS");
        assertThatThrownBy(() -> jdbc.update("UPDATE upgrade_probe.datasource SET access_mode = 'NOBODY'"))
                .hasMessageContaining("ck_datasource_access_mode");

        for (long[] grant : new long[][]{{existing, editor}, {existing, other}, {rolledBack, other}}) {
            jdbc.update("INSERT INTO upgrade_probe.datasource_grant VALUES (?, ?, ?, 'gone', now())", grant[0], grant[1],
                    Long.MAX_VALUE);
        }
        jdbc.update("DELETE FROM upgrade_probe.datasource WHERE id = ?", rolledBack);
        jdbc.update("DELETE FROM upgrade_probe.app_user WHERE id = ?", editor);
        assertThat(jdbc.queryForList("SELECT datasource_id, user_id FROM upgrade_probe.datasource_grant"))
                .containsExactly(Map.of("datasource_id", existing, "user_id", other));
    }

    private long insertUser(String schema, String username, String role) {
        return jdbc.queryForObject("INSERT INTO " + schema + """
                .app_user (username, display_name, role, enabled, password_hash, password_changed_at, created_at,
                           updated_at)
                VALUES (?, ?, ?, true, 'x', now(), now(), now()) RETURNING id""", Long.class, username, username, role);
    }

    /** With the columns v1.3.0 knows. */
    private long insertDatasource(String schema, String name, long ownerId) {
        return jdbc.queryForObject("INSERT INTO " + schema + """
                .datasource (name, type, host, port, database_name, username, password_ciphertext, timezone,
                             privilege_level, privilege_findings, privilege_checked_at, owner_id, created_at, updated_at)
                VALUES (?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'UTC', 'READ_ONLY', '[]', now(), ?, now(),
                        now()) RETURNING id""", Long.class, name, ownerId);
    }

    @Test
    void migrationThatNeedsSuperuserRightsFails() {
        Flyway probe = Flyway.configure()
                .dataSource(METADB.getJdbcUrl(), APP_USER, APP_PASSWORD)
                .locations("classpath:db/migration-needs-superuser")
                // Own schema, so Flyway does not refuse to run on the already migrated "public".
                .schemas("superuser_probe")
                .load();

        assertThatThrownBy(probe::migrate).isInstanceOf(FlywayException.class)
                .hasMessageContaining("permission denied to create extension \"file_fdw\"");
    }

    /** Same statements as the metadb initdb script of 架构 §1.2, run as the container's superuser. */
    private static PostgreSQLContainer startWithAppRole() {
        PostgreSQLContainer container = new PostgreSQLContainer("postgres:18.7");
        container.start();
        try (Connection superuser = DriverManager.getConnection(
                container.getJdbcUrl(), container.getUsername(), container.getPassword())) {
            String db = container.getDatabaseName();
            execFormatted(superuser, "SELECT format('CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE "
                    + "NOREPLICATION NOBYPASSRLS PASSWORD %L', ?, ?)", APP_USER, APP_PASSWORD);
            execFormatted(superuser, "SELECT format('ALTER DATABASE %I OWNER TO %I', ?, ?)", db, APP_USER);
            execFormatted(superuser, "SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', ?)", db);
        } catch (SQLException e) {
            throw new IllegalStateException("could not create the app role", e);
        }
        return container;
    }

    /** Builds a statement with format() and runs it, like psql's \gexec. */
    private static void execFormatted(Connection connection, String formatQuery, String... args) throws SQLException {
        String statement;
        try (PreparedStatement format = connection.prepareStatement(formatQuery)) {
            for (int i = 0; i < args.length; i++) {
                format.setString(i + 1, args[i]);
            }
            try (ResultSet rs = format.executeQuery()) {
                rs.next();
                statement = rs.getString(1);
            }
        }
        try (Statement exec = connection.createStatement()) {
            exec.execute(statement);
        }
    }
}
