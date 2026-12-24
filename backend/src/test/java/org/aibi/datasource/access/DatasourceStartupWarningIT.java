package org.aibi.datasource.access;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.aibi.BiApplication;
import org.aibi.TestcontainersConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 架构 §2.14.6: real application starts on one database warn about datasources open to every EDITOR. */
@ExtendWith(OutputCaptureExtension.class)
class DatasourceStartupWarningIT {

    private static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:18.7");

    @BeforeAll
    static void start() {
        DB.start();
    }

    @AfterAll
    static void stop() {
        DB.stop();
    }

    @Test
    void startWarnsWhileDatasourcesAreOpenToAllEditors(CapturedOutput output) {
        run();
        assertThat(output.getAll()).contains("Tomcat started on port").doesNotContain("open_to_all_editors");

        JdbcClient jdbc = JdbcClient.create(
                new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
        for (Map.Entry<String, String> datasource : Map.of("open-1", "ALL_EDITORS", "open-2", "ALL_EDITORS",
                "restricted", "GRANTED").entrySet()) {
            jdbc.sql("""
                    INSERT INTO datasource (name, type, host, port, database_name, username, password_ciphertext,
                                            privilege_level, privilege_checked_at, access_mode, owner_id, created_at,
                                            updated_at)
                    SELECT ?, 'POSTGRESQL', 'db', 5432, 'shop', 'reader', 'v1:x', 'READ_ONLY', now(), ?, id, now(), now()
                      FROM app_user""")
                    .params(datasource.getKey(), datasource.getValue()).update();
        }
        run();
        assertThat(output.getAll()).containsOnlyOnce("datasource.open_to_all_editors count=2");
        assertThat(output.getAll().lines().filter(line -> line.contains("open_to_all_editors")))
                .singleElement().asString().contains("WARN");

        jdbc.sql("UPDATE datasource SET access_mode = 'GRANTED'").update();
        run();
        assertThat(output.getAll()).containsOnlyOnce("open_to_all_editors");
    }

    /** The real application on a random port; the OS environment is removed so it cannot interfere. */
    private static void run() {
        SpringApplication application = new SpringApplication(BiApplication.class);
        application.addInitializers(context -> {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.addFirst(new MapPropertySource("test-variables", Map.of(
                    "BI_DB_URL", DB.getJdbcUrl(),
                    "BI_DB_USERNAME", DB.getUsername(),
                    "BI_DB_PASSWORD", DB.getPassword(),
                    "BI_ENCRYPTION_KEY", TestcontainersConfig.ENCRYPTION_KEY,
                    "BI_ADMIN_USERNAME", TestcontainersConfig.ADMIN_USERNAME,
                    "BI_ADMIN_PASSWORD", TestcontainersConfig.ADMIN_PASSWORD,
                    "server.port", "0")));
        });
        application.run().close();
    }
}
