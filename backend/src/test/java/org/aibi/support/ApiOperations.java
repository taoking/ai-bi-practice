package org.aibi.support;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * The operations of the API as {@code METHOD /path}: those of the running application and those of openapi.yaml, for the
 * tests that hold a decision about each of them against both.
 */
public final class ApiOperations {

    /** Not API operations and not in openapi.yaml, and why. */
    public static final Map<String, String> EXEMPT = Map.of(
            "ANY /error", "target of the servlet error dispatch",
            "GET /v3/api-docs", "springdoc, a test dependency: not in production",
            "GET /v3/api-docs.yaml", "springdoc, a test dependency: not in production");

    /**
     * An operation of the contract without an endpoint yet.
     *
     * @param datasourceAccess   {@code x-datasource-access} in openapi.yaml
     * @param resourceVisibility {@code x-resource-visibility} in openapi.yaml
     * @param issue              the one that adds the endpoint
     */
    public record NotYet(String datasourceAccess, String resourceVisibility, String issue) {
    }

    /**
     * Compared with the contract like the decisions of the tests (架构 §2.15.17). The issue that adds the endpoint moves
     * it from here to the decisions of both; {@code DatasourceAccessCoverageIT} fails until it does. The last one also
     * brings back the assertion that this is empty.
     */
    public static final Map<String, NotYet> NOT_YET = Map.of(
            "POST /api/reports/preview/sql", new NotYet("REQUIRED", "NONE", "R-57 (#673)"),
            "POST /api/reports/{id}/sql", new NotYet("REQUIRED", "REQUIRED", "R-57 (#673)"),
            "POST /api/reports/template-import", new NotYet("NONE", "NONE", "R-60 (#677)"));

    /** Maven runs tests with backend/ as the working directory. */
    private static final Path CONTRACT = Path.of("..", "docs", "03-设计", "openapi.yaml");

    private ApiOperations() {
    }

    /** One entry for every mapping; {@code ANY} for one that does not name its methods. */
    public static List<String> mapped(List<RequestMappingHandlerMapping> mappings) {
        return mapped(mappings, handler -> true);
    }

    public static List<String> mapped(List<RequestMappingHandlerMapping> mappings, Predicate<HandlerMethod> which) {
        List<String> operations = new ArrayList<>();
        for (RequestMappingHandlerMapping mapping : mappings) {
            mapping.getHandlerMethods().forEach((info, handler) -> {
                if (which.test(handler)) {
                    Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
                    List<String> names = methods.isEmpty() ? List.of("ANY") : methods.stream().map(Enum::name).toList();
                    names.forEach(name -> info.getPatternValues()
                            .forEach(pattern -> operations.add(name + " " + pattern)));
                }
            });
        }
        return operations;
    }

    /** What openapi.yaml says about each operation, {@code x-} fields included. */
    @SuppressWarnings("unchecked")
    public static Map<String, Map<String, Object>> ofContract() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        Map<String, Map<String, Object>> operations = new LinkedHashMap<>();
        try (Reader reader = Files.newBufferedReader(CONTRACT)) {
            Map<String, Object> root = new Yaml(options).load(reader);
            ((Map<String, Map<String, Object>>) root.get("paths")).forEach((path, item) -> item.forEach((key, value) -> {
                // Next to the operations a path item may have "parameters", "summary" and the like.
                if (value instanceof Map<?, ?> operation && operation.containsKey("operationId")) {
                    operations.put(key.toUpperCase() + " " + path, (Map<String, Object>) operation);
                }
            }));
        }
        return operations;
    }
}
