package org.aibi.common.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/** The audit enums must match docs/03-设计/openapi.yaml: same names, same order. */
class AuditContractTest {

    /** Maven runs tests with backend/ as the working directory. */
    private static final Path CONTRACT = Path.of("..", "docs", "03-设计", "openapi.yaml");

    private static Map<String, Map<String, Object>> schemas;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadContract() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        try (Reader reader = Files.newBufferedReader(CONTRACT)) {
            Map<String, Object> root = new Yaml(options).load(reader);
            Map<String, Object> components = (Map<String, Object>) root.get("components");
            schemas = (Map<String, Map<String, Object>>) components.get("schemas");
        }
    }

    @Test
    void actionsMatchTheContractInOrder() {
        assertThat(names(AuditAction.values())).hasSize(34).isEqualTo(contractEnum("AuditAction"));
    }

    @Test
    void targetTypesMatchTheContractInOrder() {
        assertThat(names(AuditTargetType.values())).isEqualTo(contractEnum("AuditTargetType"));
    }

    @Test
    void actorTypesMatchTheContractInOrder() {
        assertThat(names(AuditActorType.values())).isEqualTo(contractEnum("AuditActorType"));
    }

    /** {@code ck_audit_log_action} and the column lengths of 数据模型 §3.13. */
    @Test
    void namesFitTheTable() {
        assertThat(names(AuditAction.values())).allMatch(name -> name.matches("[A-Z][A-Z_]{2,39}"));
        assertThat(names(AuditTargetType.values())).allMatch(name -> name.length() <= 16);
        assertThat(names(AuditActorType.values())).allMatch(name -> name.length() <= 16);
    }

    @SuppressWarnings("unchecked")
    private static List<String> contractEnum(String schema) {
        return (List<String>) schemas.get(schema).get("enum");
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }
}
