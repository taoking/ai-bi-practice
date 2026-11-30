package org.aibi.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 架构 §1.2 / §2.11 startup self-check: logs the role and warns about a superuser, never fails.
 * The non-superuser case runs through the whole application in {@code MigrationAsNonSuperuserIT}.
 */
@ExtendWith(OutputCaptureExtension.class)
class MetadbRoleCheckIT {

    static final PostgreSQLContainer METADB = new PostgreSQLContainer("postgres:18.7");

    @BeforeAll
    static void start() {
        METADB.start();
    }

    @AfterAll
    static void stop() {
        METADB.stop();
    }

    @Test
    void superuserIsLoggedAndWarned(CapturedOutput output) {
        MetadbRoleCheck.run(new DriverManagerDataSource(METADB.getJdbcUrl(), METADB.getUsername(), METADB.getPassword()));

        assertThat(output.getAll()).contains("metadb role=" + METADB.getUsername() + " superuser=true")
                .contains("metadb connection uses a superuser");
    }

    @Test
    void unreachableDatabaseOnlyWarns(CapturedOutput output) {
        // Port 1 is never listening; Flyway reports the real connection failure right after the check.
        var unreachable = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/bi", "bi_app", "s3cret-pw");

        assertThatCode(() -> MetadbRoleCheck.run(unreachable)).doesNotThrowAnyException();
        assertThat(output.getAll()).contains("metadb role check failed").doesNotContain("s3cret-pw");
    }
}
