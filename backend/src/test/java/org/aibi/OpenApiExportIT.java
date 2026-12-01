package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exports the implemented API as {@code target/openapi-actual.json} for the contract diff check
 * (架构 §5.2, #37). springdoc is a test-scoped dependency, so production has no {@code /v3/api-docs}.
 *
 * <p>{@code /error} is the servlet error dispatch target ({@code ApiErrorController}), not an API
 * operation of the contract, so it is excluded from the export.
 *
 * <p>The application's security chain denies everything outside {@code /api/**}; {@link ApiDocsAccess}
 * opens {@code /v3/api-docs} in this test only (production has neither springdoc nor this chain).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "springdoc.paths-to-exclude=/error")
@Import({TestcontainersConfig.class, OpenApiExportIT.ApiDocsAccess.class})
class OpenApiExportIT {

    static final Path EXPORT = Path.of("target", "openapi-actual.json");

    @LocalServerPort
    int port;

    @Test
    void exportsTheImplementedApi() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v3/api-docs")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode api = JsonMapper.builder().build().readTree(response.body());
        assertThat(api.get("openapi").asString()).startsWith("3.");
        assertThat(api.at("/paths/~1api~1health/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1csrf/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1login/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1logout/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1me/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1error").isMissingNode()).isTrue();

        Files.createDirectories(EXPORT.getParent());
        Files.writeString(EXPORT, response.body());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ApiDocsAccess {

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain apiDocs(HttpSecurity http) throws Exception {
            return http.securityMatcher("/v3/api-docs/**")
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }
    }
}
