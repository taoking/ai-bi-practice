package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.aibi.common.persistence.JsonbConverters;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link ChartFieldUsageWriter#extractFieldIds(JsonNode)} and {@link ChartSpecJson} jsonb mapping. */
class ChartFieldUsageWriterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void extractsDeduplicatedSortedFieldIdsAcrossAllChannelsAndClauses() {
        JsonNode spec = JSON.readTree("""
                {
                  "specVersion": 1,
                  "chartType": "LINE",
                  "datasetId": 10,
                  "dimensions": [{"fieldId": 30, "timeGrain": "MONTH"}],
                  "series": [{"fieldId": 12}],
                  "measures": [{"fieldId": 25, "aggregation": "SUM"}, {"fieldId": 25, "aggregation": "AVG"}],
                  "filters": [
                    {"fieldId": 12, "operator": "EQ", "values": ["East"]},
                    {"fieldId": 40, "operator": "IS_NOT_NULL", "values": []}
                  ],
                  "sorts": [{"fieldId": 30, "direction": "ASC"}, {"fieldId": 5, "aggregation": "COUNT", "direction": "DESC"}]
                }
                """);

        assertThat(ChartFieldUsageWriter.extractFieldIds(spec)).containsExactly(5L, 12L, 25L, 30L, 40L);
    }

    @Test
    void extractsFieldIdsFromDetailTableColumnsAndHandlesMissingOrEmptyArrays() {
        JsonNode detailSpec = JSON.readTree("""
                {
                  "specVersion": 1,
                  "chartType": "TABLE",
                  "datasetId": 1,
                  "mode": "DETAIL",
                  "columns": [{"fieldId": 9}, {"fieldId": 2}, {"fieldId": 9}],
                  "filters": [],
                  "sorts": [{"fieldId": 2, "direction": "ASC"}]
                }
                """);
        assertThat(ChartFieldUsageWriter.extractFieldIds(detailSpec)).containsExactly(2L, 9L);

        JsonNode kpiSpec = JSON.readTree("""
                {
                  "specVersion": 1,
                  "chartType": "KPI",
                  "datasetId": 1,
                  "measures": [{"fieldId": 77, "aggregation": "SUM"}]
                }
                """);
        assertThat(ChartFieldUsageWriter.extractFieldIds(kpiSpec)).containsExactly(77L);

        assertThat(ChartFieldUsageWriter.extractFieldIds(null)).isEmpty();
        assertThat(ChartFieldUsageWriter.extractFieldIds(JSON.readTree("[]"))).isEmpty();
        assertThat(ChartFieldUsageWriter.extractFieldIds(JSON.readTree("{}"))).isEmpty();
    }

    @Test
    void chartSpecJsonRoundTripsThroughSharedJsonbConverters() {
        JsonNode original = JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":3,"measures":[{"fieldId":11,"aggregation":"SUM"}]}
                """);
        ChartSpecJson wrapped = new ChartSpecJson(original);

        List<GenericConverter> converters = JsonbConverters.all();
        GenericConverter writer = converters.get(0);
        GenericConverter reader = converters.get(1);

        PGobject pgObject = (PGobject) writer.convert(wrapped,
                TypeDescriptor.valueOf(ChartSpecJson.class), TypeDescriptor.valueOf(PGobject.class));
        assertThat(pgObject).isNotNull();
        assertThat(pgObject.getType()).isEqualTo("jsonb");
        assertThat(JSON.readTree(pgObject.getValue())).isEqualTo(original);

        ChartSpecJson decoded = (ChartSpecJson) reader.convert(pgObject,
                TypeDescriptor.valueOf(PGobject.class), TypeDescriptor.valueOf(ChartSpecJson.class));
        assertThat(decoded).isNotNull();
        assertThat(decoded.value()).isEqualTo(original);
    }

    @Test
    void chartSpecJsonRejectsNonObjectNode() {
        assertThatThrownBy(() -> new ChartSpecJson(JSON.readTree("[1,2]")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChartSpecJson(null))
                .isInstanceOf(NullPointerException.class);
    }
}
