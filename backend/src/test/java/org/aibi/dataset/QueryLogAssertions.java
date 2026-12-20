package org.aibi.dataset;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.List;

import org.springframework.boot.test.system.CapturedOutput;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class QueryLogAssertions {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private QueryLogAssertions() {}

    static List<JsonNode> requestLogs(CapturedOutput output, HttpResponse<String> response) {
        String id = response.headers().firstValue("X-Request-Id").orElseThrow();
        return output.getAll().lines()
                .filter(line -> line.startsWith("{") && line.contains(id))
                .map(JSON::readTree)
                .filter(line -> id.equals(line.path("requestId").asString()))
                .toList();
    }

    static void assertQuery(CapturedOutput output, HttpResponse<String> response, String entry,
            long datasourceId, String sourceKind, Long datasetId, String... fields) {
        List<String> messages = requestLogs(output, response).stream()
                .map(line -> line.path("message").asString())
                .filter(message -> message.startsWith("query.executed ") || message.startsWith("query.failed "))
                .toList();
        assertThat(messages).hasSize(1);
        String message = messages.getFirst();
        assertThat(message)
                .startsWith(response.statusCode() < 400 ? "query.executed " : "query.failed ")
                .containsPattern(" sqlLength=[1-9][0-9]*( |$)")
                .containsPattern(" sqlSha256=[0-9a-f]{16}( |$)")
                .doesNotContainIgnoringCase("select ", "sql=");
        assertThat(message.split(" "))
                .contains("entry=" + entry, "datasourceId=" + datasourceId, "sourceKind=" + sourceKind,
                        "datasetId=" + (datasetId == null ? "-" : datasetId))
                .contains(fields);
    }
}
