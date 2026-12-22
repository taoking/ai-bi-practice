package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.BiApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PRD US-01 across real application starts on one database (架构 §2.11): a missing or invalid
 * {@code BI_ADMIN_*} variable stops startup when there are no users; the first good start creates the admin;
 * later starts ignore the variables, whatever they say. Each test starts with a database that has no tables yet.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminBootstrapIT {

    /** Spring Boot's log line once Tomcat listens. */
    static final String TOMCAT_STARTED = "Tomcat started on port";

    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:18.7");
    private static final AtomicInteger DATABASES = new AtomicInteger();

    private String url;
    private JdbcClient jdbc;

    @BeforeAll
    static void start() {
        DB.start();
    }

    @BeforeEach
    void emptyDatabase() {
        String name = "metadb" + DATABASES.incrementAndGet();
        client(DB.getJdbcUrl()).sql("CREATE DATABASE " + name).update();
        url = "jdbc:postgresql://" + DB.getHost() + ":" + DB.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + name;
        jdbc = client(url);
    }

    @AfterAll
    static void stop() {
        DB.stop();
    }

    @Test
    void firstStartNeedsValidVariablesLaterStartsIgnoreThem(CapturedOutput output) {
        Map<String, Object> missingPassword = variables("admin", null);
        Throwable failure = catchThrowable(() -> run(missingPassword));
        assertThat(NestedExceptionUtils.getMostSpecificCause(failure)).isInstanceOf(AdminBootstrap.AdminBootstrapException.class)
                .hasMessageContaining("BI_ADMIN_PASSWORD").hasMessageNotContaining("BI_ADMIN_USERNAME");
        assertThat(output.getAll()).contains("缺少环境变量 BI_ADMIN_PASSWORD");
        assertThat(userCount()).isZero();

        Throwable weak = catchThrowable(() -> run(variables("admin", "weakpassword")));
        assertThat(NestedExceptionUtils.getMostSpecificCause(weak)).hasMessageContaining("BI_ADMIN_PASSWORD 不合规");
        assertThat(output.getAll()).doesNotContain("weakpassword");
        assertThat(userCount()).isZero();
        // 架构 §2.11: the bootstrap runs before the web server listens, so a failed start never opened the port.
        assertThat(output.getAll()).doesNotContain(TOMCAT_STARTED);

        run(variables("Admin", "First-pass-1"));
        assertThat(userCount()).isEqualTo(1);
        String log = output.getAll();
        assertThat(log.indexOf("initial admin created")).isNotNegative().isLessThan(log.indexOf(TOMCAT_STARTED));
        String hash = jdbc.sql("SELECT password_hash FROM app_user WHERE username = 'Admin'").query(String.class).single();

        // Different values on a later start: nothing is overwritten or reset.
        run(variables("root", "Second-pass-2"));
        // No variables at all once users exist: still starts.
        run(variables(null, null));

        assertThat(jdbc.sql("SELECT username, password_hash, role, version FROM app_user").query().listOfRows())
                .singleElement().satisfies(row -> assertThat(row)
                        .containsEntry("username", "Admin").containsEntry("password_hash", hash)
                        .containsEntry("role", "ADMIN").containsEntry("version", 0L));
    }

    /**
     * CR-005 §3.5: the admin and its audit row are one transaction. The recorder needs a transaction, so without one
     * a new installation would not start at all.
     */
    @Test
    void firstStartOnAnEmptyDatabaseAuditsTheAdmin(CapturedOutput output) {
        run(variables("Admin", "First-pass-1"));

        long id = jdbc.sql("SELECT id FROM app_user WHERE username = 'Admin' AND role = 'ADMIN' AND enabled")
                .query(Long.class).single();
        assertThat(jdbc.sql("SELECT * FROM audit_log").query().singleRow())
                .containsEntry("action", "USER_CREATED")
                .containsEntry("actor_type", "SYSTEM").containsEntry("actor_id", null)
                .containsEntry("actor_username", null).containsEntry("actor_role", null)
                .containsEntry("target_type", "USER").containsEntry("target_id", id).containsEntry("target_name", "Admin")
                .containsEntry("client_ip", null).containsEntry("request_id", null);
        assertThat(jdbc.sql("SELECT details = '{\"role\": \"ADMIN\", \"bootstrap\": true}'::jsonb FROM audit_log")
                .query(Boolean.class).single()).isTrue();
        String hash = jdbc.sql("SELECT password_hash FROM app_user").query(String.class).single();
        assertThat(jdbc.sql("SELECT row_to_json(a)::text FROM audit_log a").query(String.class).single())
                .doesNotContain("First-pass-1", hash, "bcrypt");
        assertThat(output.getAll()).contains("initial admin created id=" + id + " username=Admin")
                .doesNotContain("First-pass-1", hash);

        // Nothing is created on a later start, so nothing is audited.
        run(variables("Admin", "First-pass-1"));
        assertThat(auditCount()).isEqualTo(1);
    }

    /** The audit row cannot be written: no admin either, startup fails, and the next start tries again. */
    @Test
    void failedAuditInsertStopsTheStartAndLeavesNoAdmin(CapturedOutput output) {
        // Creates the tables; the bootstrap fails on the missing variables.
        assertThat(catchThrowable(() -> run(variables(null, null)))).isNotNull();
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action <> 'USER_CREATED')").update();

        Throwable failure = catchThrowable(() -> run(variables("admin", "First-pass-1")));

        assertThat(failure).hasStackTraceContaining(DataIntegrityViolationException.class.getName())
                .hasStackTraceContaining("ck_test_reject");
        assertThat(userCount()).isZero();
        assertThat(auditCount()).isZero();
        assertThat(output.getAll()).doesNotContain("initial admin created", TOMCAT_STARTED, "First-pass-1", "{bcrypt}");

        jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT ck_test_reject").update();
        run(variables("admin", "First-pass-1"));
        assertThat(userCount()).isEqualTo(1);
        assertThat(auditCount()).isEqualTo(1);
    }

    private static JdbcClient client(String url) {
        return JdbcClient.create(new DriverManagerDataSource(url, DB.getUsername(), DB.getPassword()));
    }

    private long auditCount() {
        return jdbc.sql("SELECT count(*) FROM audit_log").query(Long.class).single();
    }

    private long userCount() {
        Boolean exists = jdbc.sql("SELECT to_regclass('public.app_user') IS NOT NULL").query(Boolean.class).single();
        return exists ? jdbc.sql("SELECT count(*) FROM app_user").query(Long.class).single() : 0;
    }

    private Map<String, Object> variables(String adminUsername, String adminPassword) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("BI_DB_URL", url);
        variables.put("BI_DB_USERNAME", DB.getUsername());
        variables.put("BI_DB_PASSWORD", DB.getPassword());
        variables.put("BI_ENCRYPTION_KEY", org.aibi.TestcontainersConfig.ENCRYPTION_KEY);
        variables.put("server.port", "0");
        if (adminUsername != null) {
            variables.put("BI_ADMIN_USERNAME", adminUsername);
        }
        if (adminPassword != null) {
            variables.put("BI_ADMIN_PASSWORD", adminPassword);
        }
        return variables;
    }

    /** The real application on a random port; the OS environment is removed so it cannot interfere. */
    private static void run(Map<String, Object> variables) {
        SpringApplication application = new SpringApplication(BiApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        application.addInitializers(context -> {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.addFirst(new MapPropertySource("test-variables", variables));
        });
        application.run().close();
    }
}
