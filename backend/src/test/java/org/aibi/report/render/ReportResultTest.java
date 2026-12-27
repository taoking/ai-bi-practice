package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.query.result.TimeGrain;
import org.aibi.report.render.ReportResult.Cell;
import org.aibi.report.render.ReportResult.HeaderRows;
import org.aibi.report.render.ReportResult.Margins;
import org.aibi.report.render.ReportResult.Page;
import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.ReportTemplate.Border;
import org.aibi.report.template.ReportTemplate.BorderStyle;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.Orientation;
import org.aibi.report.template.ReportTemplate.Paper;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Rounding and JSON serialization of {@link ReportResult} (CR-008 §5.5.6, 架构 §2.15.5, openapi {@code ReportResult}). */
class ReportResultTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @CsvSource({
            "0.0000,            0",
            "-0.0000,           0",
            "-0.000000001,      0",
            "0.000000004,       0",
            "0.000000005,       0.00000001",
            "1E-9,              0",
            "1E-8,              0.00000001",
            "100.00,            100",
            "29638.80,          29638.8",
            "1.234567894,       1.23456789",
            "1.234567895,       1.2345679",
            "-1.234567895,      -1.2345679",
            "1E+20,             100000000000000000000"
    })
    void decimalRoundingUsesHalfUpAtEightScaleStripsZerosAndWritesPlain(String input, String expectedPlain) {
        Object rounded = ReportResult.roundValue(new BigDecimal(input));
        assertThat(rounded).isInstanceOf(BigDecimal.class);
        assertThat(((BigDecimal) rounded).toPlainString()).isEqualTo(expectedPlain);

        Cell cell = new Cell(1, 1, null, null, new BigDecimal(input), 0);
        String rawJson = JSON.writeValueAsString(cell);
        assertThat(rawJson).isEqualTo("{\"row\":1,\"column\":1,\"value\":" + expectedPlain + ",\"style\":0}");
    }

    @Test
    void serializesAllValueTypesKeepsNullValueAndOmitsAbsentSpansAndTimeGrain() {
        ReportResult result = new ReportResult(2, 8, List.of(
                new Cell(1, 1, 2, null, "上海", 0),
                new Cell(1, 2, null, null, null, 1),
                new Cell(1, 3, null, null, 42L, 2),
                new Cell(1, 4, null, null, new BigInteger("123456789012345678901234"), 2),
                new Cell(1, 5, null, null, new BigDecimal("103974.700000000"), 1),
                new Cell(1, 6, null, null, Boolean.TRUE, 3),
                new Cell(1, 7, null, null, LocalDate.of(2026, 6, 15), 4),
                new Cell(1, 8, null, null, LocalDateTime.of(2026, 6, 15, 8, 5, 0, 999_000_000), 5)),
                List.of(
                        new Style(DataType.STRING, null),
                        new Style(DataType.DECIMAL, null),
                        new Style(DataType.INTEGER, null),
                        new Style(DataType.BOOLEAN, null),
                        new Style(DataType.DATE, TimeGrain.MONTH),
                        new Style(DataType.DATETIME, null)),
                List.of(),
                Instant.parse("2026-12-25T01:02:03Z"));

        String raw = JSON.writeValueAsString(result);
        JsonNode root = JSON.readTree(raw);

        assertThat(root.get("rowCount").asInt()).isEqualTo(2);
        assertThat(root.get("columnCount").asInt()).isEqualTo(8);
        assertThat(root.get("notices")).isEmpty();
        assertThat(root.get("generatedAt").asString()).isEqualTo("2026-12-25T01:02:03Z");

        JsonNode cells = root.get("cells");
        assertThat(cells.get(0).get("rowSpan").asInt()).isEqualTo(2);
        assertThat(cells.get(0).has("columnSpan")).isFalse();
        assertThat(cells.get(0).get("value").asString()).isEqualTo("上海");

        // Null value must stay present in JSON; absent spans must be omitted.
        assertThat(cells.get(1).has("value")).isTrue();
        assertThat(cells.get(1).get("value").isNull()).isTrue();
        assertThat(cells.get(1).has("rowSpan")).isFalse();

        assertThat(cells.get(2).get("value").asLong()).isEqualTo(42L);
        assertThat(raw).contains("123456789012345678901234");
        assertThat(raw).contains("\"value\":103974.7");
        assertThat(cells.get(5).get("value").asBoolean()).isTrue();
        assertThat(cells.get(6).get("value").asString()).isEqualTo("2026-06-15");
        assertThat(cells.get(7).get("value").asString()).isEqualTo("2026-06-15T08:05:00");

        JsonNode styles = root.get("styles");
        assertThat(styles.get(0).has("timeGrain")).isFalse();
        assertThat(styles.get(0).has("numberFormat")).isFalse();
        assertThat(styles.get(0).has("align")).isFalse();
        assertThat(styles.get(4).get("dataType").asString()).isEqualTo("DATE");
        assertThat(styles.get(4).get("timeGrain").asString()).isEqualTo("MONTH");
        assertThat(root.has("columnWidths")).isFalse();
        assertThat(root.get("page")).isEqualTo(JSON.valueToTree(Page.DEFAULT));
        assertThat(styles.get(0).propertyNames()).containsExactly("dataType");
    }

    @Test
    void serializesThePageAndTheStyleAsTheContractNamesThem() {
        ReportResult result = new ReportResult(1, 1, null,
                new Page(Paper.A4, Orientation.LANDSCAPE, new Margins(10, 11, 15, 12), new HeaderRows(2, 3), false),
                List.of(new Cell(1, 1, null, null, "城市", 0)),
                List.of(new Style(DataType.STRING, null, null, null, true, null, 14, "#C00000", "#FFFFFF",
                        new Borders(null, null, new Border(BorderStyle.THICK, "#000000"), null))),
                List.of(), Instant.parse("2026-12-27T00:00:00Z"));

        JsonNode root = JSON.readTree(JSON.writeValueAsString(result));

        assertThat(root.get("page")).isEqualTo(JSON.readTree("""
                {"paper": "A4", "orientation": "LANDSCAPE", "margins": {"top": 10, "right": 11, "bottom": 15, "left": 12},
                 "headerRows": {"from": 2, "to": 3}, "gridLines": false}"""));
        assertThat(root.at("/styles/0")).isEqualTo(JSON.readTree("""
                {"dataType": "STRING", "bold": true, "fontSize": 14, "color": "#C00000", "backgroundColor": "#FFFFFF",
                 "borders": {"bottom": {"style": "THICK", "color": "#000000"}}}"""));

        Page noHeader = new Page(Paper.A3, Orientation.PORTRAIT, new Margins(5, 5, 10, 5), null, true);
        assertThat(JSON.readTree(JSON.writeValueAsString(noHeader)).has("headerRows")).isFalse();
    }

    @Test
    void serializesColumnWidthsWithNullElementsAndStyleFormatAndAlign() {
        ReportResult result = new ReportResult(
                1,
                3,
                Arrays.asList(120, null, 240),
                List.of(new Cell(1, 1, null, null, new BigDecimal("0.297"), 0)),
                List.of(new Style(DataType.DECIMAL, null,
                        new NumberFormat(NumberFormatType.PERCENT, 1, false), TextAlign.RIGHT)),
                List.of(),
                Instant.parse("2026-12-26T00:00:00Z"));

        JsonNode root = JSON.readTree(JSON.writeValueAsString(result));
        assertThat(root.get("columnWidths")).hasSize(3);
        assertThat(root.at("/columnWidths/0").asInt()).isEqualTo(120);
        assertThat(root.at("/columnWidths/1").isNull()).isTrue();
        assertThat(root.at("/columnWidths/2").asInt()).isEqualTo(240);

        JsonNode style = root.at("/styles/0");
        assertThat(style.at("/numberFormat/type").asString()).isEqualTo("PERCENT");
        assertThat(style.at("/numberFormat/decimals").asInt()).isEqualTo(1);
        assertThat(style.at("/numberFormat/grouping").asBoolean()).isFalse();
        assertThat(style.get("align").asString()).isEqualTo("RIGHT");

        assertThatThrownBy(() -> new ReportResult(1, 2, List.of(120), List.of(), List.of(), List.of(),
                Instant.parse("2026-12-26T00:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("columnWidths");
    }
}
