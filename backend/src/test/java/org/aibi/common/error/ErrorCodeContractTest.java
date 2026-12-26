package org.aibi.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/** {@link ErrorCode} must match {@code ErrorCode} in docs/03-设计/openapi.yaml: same names, same order, same HTTP status. */
class ErrorCodeContractTest {

    /** Maven runs tests with backend/ as the working directory. */
    private static final Path CONTRACT = Path.of("..", "docs", "03-设计", "openapi.yaml");

    /** Rows of the description table: {@code | 409 | `VERSION_CONFLICT` | ... |}. */
    private static final Pattern TABLE_ROW = Pattern.compile("^\\|\\s*(\\d{3})\\s*\\|\\s*`([A-Z_]+)`\\s*\\|", Pattern.MULTILINE);

    private static Map<String, Map<String, Object>> schemas;
    private static Map<String, Object> contractSchema;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadContract() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        try (Reader reader = Files.newBufferedReader(CONTRACT)) {
            Map<String, Object> root = new Yaml(options).load(reader);
            Map<String, Object> components = (Map<String, Object>) root.get("components");
            schemas = (Map<String, Map<String, Object>>) components.get("schemas");
            contractSchema = schemas.get("ErrorCode");
        }
    }

    @Test
    void enumValuesMatchTheContractInOrder() {
        @SuppressWarnings("unchecked")
        List<String> contract = (List<String>) contractSchema.get("enum");

        assertThat(Arrays.stream(ErrorCode.values()).map(Enum::name).toList()).isEqualTo(contract);
        assertThat(contract).hasSize(38);
    }

    @Test
    void httpStatusesMatchTheContractTable() {
        Map<String, Integer> contract = new LinkedHashMap<>();
        Matcher row = TABLE_ROW.matcher((String) contractSchema.get("description"));
        while (row.find()) {
            contract.put(row.group(2), Integer.parseInt(row.group(1)));
        }

        Map<String, Integer> actual = new LinkedHashMap<>();
        for (ErrorCode code : ErrorCode.values()) {
            actual.put(code.name(), code.status().value());
        }
        assertThat(actual).isEqualTo(contract);
    }

    @Test
    void everyCodeHasAChineseDefaultMessage() {
        assertThat(ErrorCode.values()).allSatisfy(code ->
                assertThat(code.defaultMessage()).containsPattern("\\p{IsHan}"));
        assertThat(ErrorCode.INTERNAL_ERROR.defaultMessage()).isEqualTo("服务器内部错误");
    }

    @Test
    @SuppressWarnings("unchecked")
    void notFoundResourceTypesMatchTheContractInOrder() {
        Map<String, Object> properties = (Map<String, Object>) schemas.get("NotFoundDetails").get("properties");
        Map<String, Object> resourceType = (Map<String, Object>) properties.get("resourceType");
        List<String> contract = (List<String>) resourceType.get("enum");

        assertThat(Arrays.stream(NotFoundDetails.ResourceType.values()).map(Enum::name).toList())
                .hasSize(11)
                .isEqualTo(contract);
    }
}
