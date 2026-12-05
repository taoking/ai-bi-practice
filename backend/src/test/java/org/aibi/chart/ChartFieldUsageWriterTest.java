package org.aibi.chart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.List;

import org.aibi.common.persistence.JsonbConverters;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PGobject;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.GenericConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unit tests for {@link ChartFieldUsageWriter} and {@link ChartSpecJson} jsonb mapping. */
class ChartFieldUsageWriterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    @SuppressWarnings("unchecked")
    void replaceDeletesThenBatchInsertsDeduplicatedSortedFieldIds() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ChartFieldUsageWriter writer = new ChartFieldUsageWriter(jdbc);

        writer.replace(42L, List.of(30L, 12L, 30L, 5L, 12L));

        verify(jdbc).update("DELETE FROM chart_field_usage WHERE chart_id = ?", 42L);
        ArgumentCaptor<List<Long>> idsCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(
                eq("INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)"),
                idsCaptor.capture(),
                eq(ChartFieldUsageWriter.BATCH_SIZE),
                any(ParameterizedPreparedStatementSetter.class));
        assertThat(idsCaptor.getValue()).containsExactly(5L, 12L, 30L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void replaceWithEmptyCollectionOnlyDeletes() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ChartFieldUsageWriter writer = new ChartFieldUsageWriter(jdbc);

        writer.replace(42L, List.of());

        verify(jdbc).update("DELETE FROM chart_field_usage WHERE chart_id = ?", 42L);
        verify(jdbc, never()).batchUpdate(anyString(), any(), anyInt(), any(ParameterizedPreparedStatementSetter.class));
    }

    @Test
    void chartSpecJsonRoundTripsThroughSharedJsonbConverters() {
        JsonNode original = JSON.readTree("""
                {"specVersion":1,"chartType":"KPI","datasetId":3,"measures":[{"fieldId":11,"aggregation":"SUM"}],"filters":[]}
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
