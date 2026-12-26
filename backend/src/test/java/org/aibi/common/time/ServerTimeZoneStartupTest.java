package org.aibi.common.time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.Map;

import org.aibi.BiApplication;
import org.aibi.TestcontainersConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * 架构 §2.8.6: a wrong {@code BI_TIME_ZONE} stops the real application before the metadata database is touched, and a
 * usable one is logged with its source.
 */
@ExtendWith(OutputCaptureExtension.class)
class ServerTimeZoneStartupTest {

    @ParameterizedTest
    @ValueSource(strings = {"+08:00", " ", "asia/shanghai"})
    void aWrongNameFailsStartup(String timeZone, CapturedOutput output) {
        Throwable failure = catchThrowable(() -> run(timeZone));

        // Not a connection error: the zone is checked before the DataSource (架构 §2.11).
        assertThat(NestedExceptionUtils.getMostSpecificCause(failure)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BI_TIME_ZONE");
        assertThat(output.getAll()).contains("BI_TIME_ZONE 的值“" + timeZone + "”不是可用的时区名称")
                .doesNotContain("server.time_zone");
    }

    @Test
    void aGoodNameIsLoggedAndStartupGoesOnToTheDatabase(CapturedOutput output) {
        Throwable failure = catchThrowable(() -> run("America/New_York"));

        assertThat(NestedExceptionUtils.getMostSpecificCause(failure)).isInstanceOf(java.net.ConnectException.class);
        assertThat(output.getAll()).contains("server.time_zone timeZone=America/New_York source=BI_TIME_ZONE");
    }

    /** Only the source: the zone is that of the machine. */
    @Test
    void theLogTellsWhenTheSystemZoneIsUsed(CapturedOutput output) {
        catchThrowable(() -> run(null));

        assertThat(output.getAll()).containsPattern("server\\.time_zone timeZone=\\S+ source=system");
    }

    private static void run(String timeZone) {
        Map<String, Object> variables = new HashMap<>();
        // Port 1 is never listening: whatever gets past the check fails there.
        variables.put("BI_DB_URL", "jdbc:postgresql://127.0.0.1:1/bi");
        variables.put("BI_DB_USERNAME", "bi_app");
        variables.put("BI_DB_PASSWORD", "pw");
        variables.put("BI_ENCRYPTION_KEY", TestcontainersConfig.ENCRYPTION_KEY);
        if (timeZone != null) {
            variables.put("BI_TIME_ZONE", timeZone);
        }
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
