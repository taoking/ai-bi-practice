package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

/** Content comparison that decides whether {@code spec} is in the {@code changedFields} of an audit row. */
class ChartSpecJsonTest {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            // Key order and number representation do not matter.
            "{\"a\":1,\"b\":[2]}            | {\"b\":[2],\"a\":1}            | true",
            "{\"v\":[100]}                  | {\"v\":[1E+2]}                 | true",
            "{\"v\":[1.5]}                  | {\"v\":[1.50]}                 | true",
            // Adjacent decimals that would collapse to the same double.
            "{\"v\":[0.12345678901234567801]} | {\"v\":[0.12345678901234567802]} | false",
            "{\"v\":[1]}                    | {\"v\":[2]}                    | false",
            "{\"v\":[1]}                    | {\"v\":[\"1\"]}                | false",
            "{\"v\":[true]}                 | {\"v\":[false]}                | false",
            "{\"v\":[\"a\",\"b\"]}          | {\"v\":[\"b\",\"a\"]}          | false",
            "{\"v\":[1]}                    | {\"v\":[1,2]}                  | false",
            "{\"v\":[1]}                    | {\"v\":[1],\"options\":{}}     | false",
            "{\"v\":{\"x\":\"a\"}}          | {\"v\":{\"x\":\"b\"}}          | false"})
    void comparesContent(String left, String right, boolean same) {
        ChartSpecJson a = ChartSpecJson.of(JSON.readTree(left));
        ChartSpecJson b = ChartSpecJson.of(JSON.readTree(right));

        assertThat(a.hasSameContentAs(b)).isEqualTo(same);
        assertThat(b.hasSameContentAs(a)).isEqualTo(same);
    }

    @Test
    void longAndIntNodesOfTheSameValueAreTheSame() {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        ChartSpecJson normalised = new ChartSpecJson(nodes.objectNode().put("datasetId", 10L));
        ChartSpecJson readBack = new ChartSpecJson(nodes.objectNode().put("datasetId", 10));

        assertThat(normalised).isNotEqualTo(readBack);
        assertThat(normalised.hasSameContentAs(readBack)).isTrue();
    }
}
