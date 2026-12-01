package org.aibi.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.Map;

import org.aibi.BiApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.bind.validation.BindValidationException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.NestedExceptionUtils;

/**
 * 架构 §2.11 / #27: a missing {@code BI_DB_*} variable stops startup with an error naming the variable,
 * before the DataSource or Flyway touch the database. Runs the real application with the real
 * application.yml; the OS environment is removed so a developer's shell variables cannot interfere.
 */
@ExtendWith(OutputCaptureExtension.class)
class MetadbPropertiesStartupTest {

    private static final String PASSWORD = "s3cret-pw";
    private static final String ENCRYPTION_KEY = org.aibi.TestcontainersConfig.ENCRYPTION_KEY;

    @ParameterizedTest
    @ValueSource(strings = {"BI_DB_URL", "BI_DB_USERNAME", "BI_DB_PASSWORD"})
    void missingVariableFailsStartupAndNamesIt(String missing, CapturedOutput output) {
        Map<String, Object> variables = completeVariables();
        variables.remove(missing);

        Throwable failure = catchThrowable(() -> run(variables));

        assertNamesOnly(failure, missing);
        assertThat(output.getAll()).contains("APPLICATION FAILED TO START").contains(missing)
                .doesNotContain(PASSWORD);
    }

    @Test
    void blankVariableCountsAsMissing() {
        // compose turns an unset METADB_APP_PASSWORD into BI_DB_PASSWORD="" rather than leaving it unset.
        Map<String, Object> variables = completeVariables();
        variables.put("BI_DB_PASSWORD", "  ");

        assertNamesOnly(catchThrowable(() -> run(variables)), "BI_DB_PASSWORD");
    }

    @Test
    void allVariablesMissingNamesAllThree() {
        // Only the BI_DB_* variables are missing; the encryption key has its own startup test.
        Throwable failure = catchThrowable(() -> run(Map.of("BI_ENCRYPTION_KEY", ENCRYPTION_KEY)));

        assertThat(NestedExceptionUtils.getMostSpecificCause(failure)).isInstanceOf(BindValidationException.class)
                .hasMessageContainingAll("BI_DB_URL", "BI_DB_USERNAME", "BI_DB_PASSWORD");
    }

    @Test
    void toStringMasksThePassword() {
        assertThat(new MetadbProperties("jdbc:postgresql://metadb/bi", "bi_app", PASSWORD).toString())
                .contains("bi_app").doesNotContain(PASSWORD);
    }

    private static void assertNamesOnly(Throwable failure, String variable) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
        // A BindValidationException proves validation ran first: a DataSource or Flyway failure would be a
        // connection error that names no variable.
        assertThat(cause).isInstanceOf(BindValidationException.class).hasMessageContaining(variable);
        for (String other : new String[] {"BI_DB_URL", "BI_DB_USERNAME", "BI_DB_PASSWORD"}) {
            if (!other.equals(variable)) {
                assertThat(cause.getMessage()).doesNotContain(other);
            }
        }
    }

    private static Map<String, Object> completeVariables() {
        Map<String, Object> variables = new HashMap<>();
        // Port 1 is never listening: if validation did not stop startup, the DataSource would fail instead.
        variables.put("BI_DB_URL", "jdbc:postgresql://127.0.0.1:1/bi");
        variables.put("BI_DB_USERNAME", "bi_app");
        variables.put("BI_DB_PASSWORD", PASSWORD);
        variables.put("BI_ENCRYPTION_KEY", ENCRYPTION_KEY);
        return variables;
    }

    private static void run(Map<String, Object> variables) {
        SpringApplication application = new SpringApplication(BiApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.addInitializers(context -> {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.addFirst(new MapPropertySource("test-variables", variables));
        });
        application.run().close();
    }
}
