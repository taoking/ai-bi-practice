package org.aibi.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.Map;

import org.aibi.BiApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PRD US-01 across real application starts on one database (架构 §2.11): a missing or invalid
 * {@code BI_ADMIN_*} variable stops startup when there are no users; the first good start creates the admin;
 * later starts ignore the variables, whatever they say.
 */
@ExtendWith(OutputCaptureExtension.class)
class AdminBootstrapIT {

    /** Spring Boot's log line once Tomcat listens. */
    static final String TOMCAT_STARTED = "Tomcat started on port";

    static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:18.7");
    static JdbcClient jdbc;

    @BeforeAll
    static void start() {
        DB.start();
        jdbc = JdbcClient.create(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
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

    private static long userCount() {
        Boolean exists = jdbc.sql("SELECT to_regclass('public.app_user') IS NOT NULL").query(Boolean.class).single();
        return exists ? jdbc.sql("SELECT count(*) FROM app_user").query(Long.class).single() : 0;
    }

    private static Map<String, Object> variables(String adminUsername, String adminPassword) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("BI_DB_URL", DB.getJdbcUrl());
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
