package org.aibi.query.result;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.Consumer;

import org.aibi.common.type.DataType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON of {@link ResultColumn} (openapi.yaml {@code ResultColumn}, #458) as the application writes it: with the
 * mapper Spring Boot configures from {@code application.yml}, not a bare one.
 */
class ResultColumnJsonTest {

    private static void withApplicationMapper(Consumer<JsonMapper> test) {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .run(context -> {
                    JsonMapper mapper = context.getBean(JsonMapper.class);
                    // Set in application.yml and off by default: proves that the file was read.
                    assertThat(mapper.isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)).isTrue();
                    test.accept(mapper);
                });
    }

    @Test
    void aMissingAggregationAndTimeGrainAreLeftOutAndAMissingFieldIdIsNull() {
        ResultColumn column = new ResultColumn("c0", ColumnKind.COLUMN, null, "region", DataType.STRING, null, null);

        withApplicationMapper(mapper -> {
            String json = "{\"key\":\"c0\",\"kind\":\"COLUMN\",\"fieldId\":null,\"label\":\"region\",\"dataType\":\"STRING\"}";
            assertThat(mapper.readTree(mapper.writeValueAsString(column))).isEqualTo(mapper.readTree(json));
            assertThat(mapper.readTree(mapper.writeValueAsString(new QueryResult(List.of(column), List.of(), false, 1)))
                    .get("columns").get(0)).isEqualTo(mapper.readTree(json));
        });
    }

    @Test
    void eachIsWrittenWhenSetWithoutTheOther() {
        ResultColumn measure = new ResultColumn("m0", ColumnKind.MEASURE, 6L, "金额", DataType.DECIMAL, Aggregation.SUM,
                null);
        ResultColumn month = new ResultColumn("d0", ColumnKind.DIMENSION, 5L, "日期", DataType.DATE, null,
                TimeGrain.MONTH);

        withApplicationMapper(mapper -> {
            assertThat(mapper.readTree(mapper.writeValueAsString(measure))).isEqualTo(mapper.readTree("""
                    {"key": "m0", "kind": "MEASURE", "fieldId": 6, "label": "金额", "dataType": "DECIMAL",
                     "aggregation": "SUM"}"""));
            assertThat(mapper.readTree(mapper.writeValueAsString(month))).isEqualTo(mapper.readTree("""
                    {"key": "d0", "kind": "DIMENSION", "fieldId": 5, "label": "日期", "dataType": "DATE",
                     "timeGrain": "MONTH"}"""));
        });
    }
}
