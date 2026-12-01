package org.aibi.common.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.HashMap;
import java.util.Map;

import org.aibi.BiApplication;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * PRD US-13: a missing or malformed {@code BI_ENCRYPTION_KEY} stops the real application at startup, before the
 * metadata database is touched, and the log names the variable but never prints the value.
 */
@ExtendWith(OutputCaptureExtension.class)
class EncryptionKeyStartupTest {

    @Test
    void missingKeyFailsStartup(CapturedOutput output) {
        Throwable failure = catchThrowable(() -> run(null));

        assertThat(NestedExceptionUtils.getMostSpecificCause(failure))
                .isInstanceOf(CredentialCipher.InvalidEncryptionKeyException.class)
                .hasMessageContaining("BI_ENCRYPTION_KEY");
        assertThat(output.getAll()).contains("必须设置环境变量 BI_ENCRYPTION_KEY");
    }

    /** 31 bytes; a URL-safe key; plain text. */
    @ParameterizedTest
    @ValueSource(strings = {
        "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZQ==",
        "_-EyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "Totally-Not-A-Key-12345"})
    void malformedKeyFailsStartupWithoutPrintingIt(String key, CapturedOutput output) {
        Throwable failure = catchThrowable(() -> run(key));

        // The cipher, not a connection error: the key is checked before the DataSource (架构 §2.11).
        assertThat(NestedExceptionUtils.getMostSpecificCause(failure))
                .isInstanceOf(CredentialCipher.InvalidEncryptionKeyException.class);
        assertThat(output.getAll()).contains("BI_ENCRYPTION_KEY 必须是 32 字节密钥的 Base64").doesNotContain(key);
    }

    private static void run(String key) {
        Map<String, Object> variables = new HashMap<>();
        // Port 1 is never listening: if the key check did not stop startup first, the DataSource would fail instead.
        variables.put("BI_DB_URL", "jdbc:postgresql://127.0.0.1:1/bi");
        variables.put("BI_DB_USERNAME", "bi_app");
        variables.put("BI_DB_PASSWORD", "pw");
        if (key != null) {
            variables.put("BI_ENCRYPTION_KEY", key);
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
