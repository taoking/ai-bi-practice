package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.web.PageQuery;
import org.aibi.query.result.QueryResult;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;

import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exports the implemented API as {@code target/openapi-actual.json} for the contract diff check
 * (架构 §5.2, #37). springdoc is a test-scoped dependency, so production has no {@code /v3/api-docs}.
 *
 * <p>{@code /error} is the servlet error dispatch target ({@code ApiErrorController}), not an API
 * operation of the contract, so it is excluded from the export.
 *
 * <p>The springdoc properties only make the export describe what the controllers actually bind;
 * {@link CsrfToken} and the {@link CurrentUser} principal are resolved by Spring Security, not sent by
 * clients; {@link PageQuery} is built by
 * {@code PageQueryArgumentResolver} from the raw query parameters that {@link PageQueryParams} lists. The cells of
 * {@link QueryResult#rows()} are {@code Object} to Java; {@link ApiDocsAccess#queryResultCells()} gives them the type
 * that {@code RowsSerializer} actually writes ({@code CellValue} in openapi.yaml).
 *
 * <p>The application's security chain denies everything outside {@code /api/**}; {@link ApiDocsAccess}
 * opens {@code /v3/api-docs} in this test only (production has neither springdoc nor this chain).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "springdoc.paths-to-exclude=/error",
        // request records share simple names (UserRequests.Create, DatasourceRequests.Create)
        "springdoc.use-fqn=true",
        // PageQuery is bound from page/size/sort/q, not one object parameter
        "springdoc.default-flat-param-object=true",
        "springdoc.default-produces-media-type=application/json"
})
@Import({TestcontainersConfig.class, OpenApiExportIT.ApiDocsAccess.class})
class OpenApiExportIT {

    static final Path EXPORT = Path.of("target", "openapi-actual.json");
    /** openapi.yaml {@code CellValue}: what {@code RowsSerializer} writes for a cell (PRD US-24). */
    static final List<String> CELL_TYPES = List.of("string", "number", "boolean", "null");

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
        JsonNode cell = api.at("/components/schemas/" + QueryResult.class.getName() + "/properties/rows/items/items/type");
        assertThat(cell.isArray()).as("QueryResult cell type: %s", cell).isTrue();
        assertThat(cell.values().stream().map(JsonNode::asString).toList()).containsExactlyElementsOf(CELL_TYPES);

        Files.createDirectories(EXPORT.getParent());
        Files.writeString(EXPORT, response.body());
    }

    /**
     * The query parameters behind {@link PageQuery} as clients send them (PRD §2.6). Hand-written:
     * keep it in step with {@code PageQueryArgumentResolver}, which springdoc cannot see.
     */
    record PageQueryParams(Integer page, Integer size, String sort, String q) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ApiDocsAccess {

        static {
            SpringDocUtils.getConfig()
                    .addRequestWrapperToIgnore(CsrfToken.class)
                    .addRequestWrapperToIgnore(CurrentUser.class)
                    .replaceParameterObjectWithClass(PageQuery.class, PageQueryParams.class);
        }

        /**
         * {@code List<List<Object>>} gives the cells an empty schema; they are the JSON types of
         * {@code CellValue}. Hand-written: keep it in step with {@code RowsSerializer}.
         */
        @Bean
        OpenApiCustomizer queryResultCells() {
            return api -> {
                Schema<?> result = api.getComponents().getSchemas().get(QueryResult.class.getName());
                if (result == null) {
                    return; // no endpoint returns a QueryResult yet; the assertion in the test reports it
                }
                Schema<?> row = result.getProperties().get("rows").getItems();
                row.setItems(new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)));
            };
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain apiDocs(HttpSecurity http) throws Exception {
            return http.securityMatcher("/v3/api-docs/**")
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }
    }
}
