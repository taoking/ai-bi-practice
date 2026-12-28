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

    /** 数据模型 §1.1, §2 rule 8, §7.1: all 20 domain tables and named indexes exist after V1～V12. */
    @Test
    void allTwentyTablesAndNamedIndexesExistAfterV12() {
        java.util.List<String> tables = jdbc.queryForList("""
                SELECT tablename FROM pg_tables
                 WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history'
                 ORDER BY tablename""", String.class);
        assertThat(tables).containsExactly(
                "app_user",
                "audit_log",
                "chart",
                "chart_field_usage",
                "chart_visibility_user",
                "dashboard",
                "dashboard_chart",
                "dashboard_filter_usage",
                "dashboard_visibility_user",
                "dataset",
                "dataset_field",
                "datasource",
                "datasource_grant",
                "datasource_sync",
                "report",
                "report_dataset",
                "report_field_usage",
                "report_visibility_user",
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

        assertThat(jdbc.queryForList("""
                SELECT indexname FROM pg_indexes
                 WHERE schemaname = 'public' AND tablename IN ('report', 'report_dataset', 'report_field_usage')
                 ORDER BY indexname""", String.class))
                .containsExactly("ix_report_dataset_dataset_id", "ix_report_field_usage_field",
                        "ix_report_field_usage_field_id", "ix_report_owner_id", "pk_report", "pk_report_dataset",
                        "pk_report_field_usage");
        // The services match the foreign keys by these names (架构 §2.5.4).
        assertThat(jdbc.queryForList("""
                SELECT conname FROM pg_constraint
                 WHERE conrelid IN ('report'::regclass, 'report_dataset'::regclass, 'report_field_usage'::regclass)
                   AND contype IN ('c', 'f', 'p', 'u')
                 ORDER BY conname""", String.class))
                .containsExactly("ck_report_name", "ck_report_template_object", "ck_report_visibility",
                        "fk_report_dataset_dataset_id", "fk_report_dataset_report_id", "fk_report_field_usage_field",
                        "fk_report_field_usage_report_id", "fk_report_owner_id", "pk_report", "pk_report_dataset",
                        "pk_report_field_usage");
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

    /** Upgrading from v1.4.0 (V10) with data: no row changes, and what a report uses can no longer be deleted (§7.2). */
    @Test
    void v11KeepsExistingRowsAndReportsProtectWhatTheyUse() {
        String schema = "upgrade_probe_v11";
        org.flywaydb.core.api.configuration.FluentConfiguration probe = Flyway.configure()
                .dataSource(METADB.getJdbcUrl(), APP_USER, APP_PASSWORD).schemas(schema);
        probe.target("10").load().migrate();
        long admin = insertUser(schema, "admin", "ADMIN");
        long author = insertUser(schema, "author", "EDITOR");
        long datasource = insertDatasource(schema, "shop", admin);
        long dataset = insertDataset(schema, "orders", datasource, admin);
        long unusedDataset = insertDataset(schema, "customers", datasource, admin);
        long field = insertField(schema, dataset, "region", 1);
        long unusedField = insertField(schema, dataset, "city", 2);
        long otherDatasetsField = insertField(schema, unusedDataset, "name", 1);
        java.util.List<String> tables = java.util.List.of("app_user", "datasource", "dataset", "dataset_field");
        Map<String, Object> before = rows(schema, tables);

        assertThat(probe.target("11").load().migrate().migrationsExecuted).isEqualTo(1);

        assertThat(rows(schema, tables)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_probe_v11.report", Long.class)).isZero();

        String insertReport = """
                INSERT INTO upgrade_probe_v11.report (name, visibility, template_version, template, owner_id, created_at,
                                                      updated_at)
                VALUES ('monthly', ?, 1, CAST(? AS jsonb), ?, now(), now()) RETURNING id""";
        long report = jdbc.queryForObject(insertReport, Long.class, "UNPUBLISHED", "{}", author);
        assertThatThrownBy(() -> jdbc.queryForObject(insertReport, Long.class, "NOBODY", "{}", author))
                .hasMessageContaining("ck_report_visibility");
        assertThatThrownBy(() -> jdbc.queryForObject(insertReport, Long.class, "ALL_USERS", "[]", author))
                .hasMessageContaining("ck_report_template_object");
        String insertUsage = "INSERT INTO upgrade_probe_v11.report_field_usage VALUES (?, ?, ?)";
        assertThatThrownBy(() -> jdbc.update(insertUsage, report, dataset, otherDatasetsField))
                .hasMessageContaining("fk_report_field_usage_field");
        jdbc.update(insertUsage, report, dataset, field);

        // Without its report_dataset row the field alone protects the dataset, so each constraint is seen on its own.
        assertRefused("DELETE FROM upgrade_probe_v11.dataset WHERE id = ?", dataset, "fk_report_field_usage_field");
        jdbc.update("INSERT INTO upgrade_probe_v11.report_dataset VALUES (?, ?), (?, ?)", report, dataset, report,
                unusedDataset);
        assertRefused("DELETE FROM upgrade_probe_v11.dataset WHERE id = ?", unusedDataset,
                "fk_report_dataset_dataset_id");
        assertRefused("DELETE FROM upgrade_probe_v11.dataset_field WHERE id = ?", field, "fk_report_field_usage_field");
        assertRefused("DELETE FROM upgrade_probe_v11.app_user WHERE id = ?", author, "fk_report_owner_id");
        assertThat(jdbc.update("DELETE FROM upgrade_probe_v11.dataset_field WHERE id = ?", unusedField)).isOne();

        // The usage rows go with their report, and nothing is protected any more.
        assertThat(jdbc.update("DELETE FROM upgrade_probe_v11.report WHERE id = ?", report)).isOne();
        assertThat(jdbc.update("DELETE FROM upgrade_probe_v11.dataset")).isEqualTo(2);
        assertThat(jdbc.update("DELETE FROM upgrade_probe_v11.app_user WHERE id = ?", author)).isOne();
    }

    /** V12 keeps existing visibility and the defaults seen by a rolled-back application. */
    @Test
    void v12PreservesExistingResourcesAndCascadesOnlyMemberships() {
        String schema = "upgrade_probe_v12";
        var probe = Flyway.configure().dataSource(METADB.getJdbcUrl(), APP_USER, APP_PASSWORD).schemas(schema);
        probe.target("11").load().migrate();
        long owner = insertUser(schema, "owner", "EDITOR");
        long admin = insertUser(schema, "admin", "ADMIN");
        long viewer = insertUser(schema, "viewer", "VIEWER");
        long other = insertUser(schema, "other", "VIEWER");
        long dataset = insertDataset(schema, "orders", insertDatasource(schema, "shop", owner), owner);
        String chart = """
                INSERT INTO upgrade_probe_v12.chart
                    (name, chart_type, dataset_id, spec_version, spec, owner_id, created_at, updated_at)
                VALUES ('orders', 'TABLE', ?, 1, '{}', ?, now(), now())""";
        String dashboard = """
                INSERT INTO upgrade_probe_v12.dashboard (name, owner_id, created_at, updated_at)
                VALUES ('sales', ?, now(), now())""";
        jdbc.update(chart, dataset, owner);
        jdbc.update(dashboard, owner);
        jdbc.update("""
                INSERT INTO upgrade_probe_v12.report
                    (name, visibility, template_version, template, owner_id, created_at, updated_at)
                VALUES ('draft', 'UNPUBLISHED', 1, '{}', ?, now(), now()),
                       ('live', 'ALL_USERS', 1, '{}', ?, now(), now())""", owner, owner);
        var reports = rows(schema, java.util.List.of("report"));

        assertThat(probe.target("12").load().migrate().migrationsExecuted).isOne();
        assertThat(rows(schema, java.util.List.of("report"))).isEqualTo(reports);
        jdbc.update(chart, dataset, owner);
        jdbc.update(dashboard, owner);

        var resources = java.util.List.of("chart", "dashboard", "report");
        for (String resource : resources) {
            String table = schema + "." + resource;
            String members = resource + "_visibility_user";
            if (!resource.equals("report")) {
                assertThat(jdbc.queryForList("SELECT visibility FROM " + table, String.class))
                        .containsExactly("ALL_USERS", "ALL_USERS");
            }
            assertThatThrownBy(() -> jdbc.update("UPDATE " + table + " SET visibility = ?",
                    resource.equals("report") ? "INVALID" : "UNPUBLISHED"))
                    .hasMessageContaining("ck_" + resource + "_visibility");
            assertThatThrownBy(() -> jdbc.update("UPDATE " + table + " SET visibility = NULL"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(jdbc.update("UPDATE " + table + " SET visibility = 'SPECIFIC_USERS'")).isEqualTo(2);
            assertThat(jdbc.queryForList("""
                    SELECT indexname FROM pg_indexes WHERE schemaname = ? AND tablename = ?
                    ORDER BY indexname""", String.class, schema, members))
                    .containsExactly("ix_" + members + "_user_id", "pk_" + members);
            var ids = jdbc.queryForList("SELECT id FROM " + table + " ORDER BY id", Long.class);
            String grant = "INSERT INTO " + schema + "." + members + " VALUES (?, ?, ?, 'admin', now())";
            jdbc.update(grant, ids.getFirst(), viewer, admin);
            jdbc.update(grant, ids.getFirst(), other, admin);
            jdbc.update(grant, ids.getLast(), other, admin);
            assertThatThrownBy(() -> jdbc.update(grant, ids.getFirst(), viewer, admin))
                    .hasMessageContaining("pk_" + members);
            assertThatThrownBy(() -> jdbc.update(grant, -1, viewer, admin))
                    .hasMessageContaining("fk_" + members + "_" + resource + "_id");
            assertThatThrownBy(() -> jdbc.update(grant, ids.getFirst(), -1, admin))
                    .hasMessageContaining("fk_" + members + "_user_id");
            jdbc.update("DELETE FROM " + table + " WHERE id = ?", ids.getLast());
            assertThat(jdbc.queryForList("SELECT user_id FROM " + schema + "." + members, Long.class))
                    .containsExactlyInAnyOrder(viewer, other);
        }
        jdbc.update("DELETE FROM upgrade_probe_v12.app_user WHERE id IN (?, ?)", viewer, admin);
        for (String resource : resources) {
            assertThat(jdbc.queryForList("SELECT user_id, granted_by_id, granted_by_name FROM "
                    + schema + "." + resource + "_visibility_user"))
                    .containsExactly(Map.of("user_id", other, "granted_by_id", admin, "granted_by_name", "admin"));
        }
    }

    private void assertRefused(String delete, long id, String constraint) {
        assertThatThrownBy(() -> jdbc.update(delete, id)).hasMessageContaining("\"" + constraint + "\"");
    }

    /** All rows of the tables, by table. */
    private Map<String, Object> rows(String schema, java.util.List<String> tables) {
        Map<String, Object> rows = new java.util.LinkedHashMap<>();
        for (String table : tables) {
            rows.put(table, jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + schema + "." + table + " t ORDER BY id",
                    String.class));
        }
        return rows;
    }

    private long insertDataset(String schema, String name, long datasourceId, long ownerId) {
        return jdbc.queryForObject("INSERT INTO " + schema + """
                .dataset (name, kind, datasource_id, source_schema, source_table, owner_id, created_at, updated_at)
                VALUES (?, 'TABLE', ?, 'sample', ?, ?, now(), now()) RETURNING id""", Long.class, name, datasourceId, name,
                ownerId);
    }

    private long insertField(String schema, long datasetId, String column, int ordinal) {
        return jdbc.queryForObject("INSERT INTO " + schema + """
                .dataset_field (dataset_id, column_name, ordinal, db_type, data_type, display_name, role)
                VALUES (?, ?, ?, 'text', 'STRING', ?, 'DIMENSION') RETURNING id""", Long.class, datasetId, column, ordinal,
                column);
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
