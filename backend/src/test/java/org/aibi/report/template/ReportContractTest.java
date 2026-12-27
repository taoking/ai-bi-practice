package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.aibi.report.render.ReportDataInvalidDetails;
import org.aibi.report.render.ReportLayout;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The enums and limits of templates and results against docs/03-设计/openapi.yaml. */
class ReportContractTest {

    private static Map<String, Object> schemas;

    @BeforeAll
    static void loadContract() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        try (Reader reader = Files.newBufferedReader(Path.of("..", "docs", "03-设计", "openapi.yaml"))) {
            Map<String, Object> root = new Yaml(options).load(reader);
            schemas = at(root, "components", "schemas");
        }
    }

    @Test
    void reasonsAreThoseOfTheContract() {
        assertThat(names(ReportInvalidReason.values()))
                .hasSize(44)
                .isEqualTo(at(schemas, "ReportInvalidReason").get("enum"));
        assertThat(names(ReportDataInvalidDetails.Reason.values()))
                .isEqualTo(at(schemas, "ReportDataInvalidDetails", "properties", "reason").get("enum"));
        assertThat(names(ReportTemplate.NumberFormatType.values()))
                .isEqualTo(at(schemas, "ReportNumberFormatType").get("enum"));
        assertThat(names(ReportTemplate.Expand.values()))
                .isEqualTo(at(schemas, "ReportCell", "properties", "expand").get("enum"));
        assertThat(names(ReportTemplate.TextAlign.values()))
                .isEqualTo(at(schemas, "ReportTextAlign").get("enum"));
        assertThat(names(ReportTemplate.BorderStyle.values()))
                .isEqualTo(at(schemas, "ReportBorder", "properties", "style").get("enum"));
        assertThat(names(ReportTemplate.Paper.values()))
                .isEqualTo(at(schemas, "ReportPaper").get("enum"));
        assertThat(names(ReportTemplate.Orientation.values()))
                .isEqualTo(at(schemas, "ReportOrientation").get("enum"));
        assertThat(names(ReportTemplate.ParameterType.values()))
                .isEqualTo(at(schemas, "ReportParameterType").get("enum"));
        assertThat(names(ReportTemplate.ParameterValueType.values()))
                .isEqualTo(at(schemas, "ReportParameterValueType").get("enum"));
        assertThat(names(ReportTemplate.RelativePreset.values()))
                .isEqualTo(at(schemas, "ReportRelativePreset").get("enum"));
        assertThat(names(ReportTemplate.DateOffsetUnit.values()))
                .isEqualTo(at(schemas, "ReportDateOffset", "properties", "unit").get("enum"));
    }

    @Test
    void limitsAreThoseOfTheContract() {
        assertThat(names(ReportTooLargeDetails.Limit.values()))
                .hasSize(10)
                .isEqualTo(at(schemas, "ReportTooLargeDetails", "properties", "limit").get("enum"));
        Map<String, Object> template = at(schemas, "ReportTemplate", "properties");
        assertThat(at(template, "rowCount")).containsEntry("maximum", TemplateParser.MAX_ROWS);
        assertThat(at(template, "columnCount")).containsEntry("maximum", TemplateParser.MAX_COLUMNS);
        assertThat(at(template, "cells")).containsEntry("maxItems", TemplateParser.MAX_CELLS);
        assertThat(at(template, "sources")).containsEntry("maxItems", TemplateParser.MAX_SOURCES);
        assertThat(at(schemas, "ReportSource", "properties", "links")).containsEntry("maxItems", TemplateParser.MAX_LINKS);
        assertThat(at(template, "parameters")).containsEntry("maxItems", TemplateParser.MAX_PARAMETERS);
        assertThat(at(template, "columnWidths")).containsEntry("maxItems", TemplateParser.MAX_COLUMNS);
        assertThat(at(schemas, "ReportColumnWidth", "properties", "width"))
                .containsEntry("minimum", ReportTemplate.ColumnWidth.MIN_WIDTH)
                .containsEntry("maximum", ReportTemplate.ColumnWidth.MAX_WIDTH);
        assertThat(at(schemas, "ReportCell", "properties", "rowSpan")).containsEntry("maximum", TemplateParser.MAX_ROWS);
        assertThat(at(schemas, "ReportCell", "properties", "columnSpan"))
                .containsEntry("maximum", TemplateParser.MAX_COLUMNS);
        assertThat(at(schemas, "ReportNumberFormat", "properties", "decimals"))
                .containsEntry("maximum", ReportTemplate.NumberFormat.MAX_DECIMALS);
        assertThat(at(schemas, "ReportInvalidDetails", "properties", "problems"))
                .containsEntry("maxItems", ReportInvalidDetails.MAX_PROBLEMS);
        assertThat(ReportLayout.MAX_RESULT_COLUMNS).isEqualTo(200);
    }

    @Test
    void tooLargeDetailsSerializesRowAndColumnOnlyWhenPresent() {
        JsonMapper json = JsonMapper.builder().build();
        JsonNode cellText = json.valueToTree(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.CELL_TEXT_LENGTH, 32_767, null, 3, 4));
        assertThat(cellText.propertyNames()).containsExactlyInAnyOrder("limit", "max", "row", "column");
        assertThat(cellText.get("limit").asString()).isEqualTo("CELL_TEXT_LENGTH");
        assertThat(cellText.get("max").asLong()).isEqualTo(32_767);
        assertThat(cellText.get("row").asInt()).isEqualTo(3);
        assertThat(cellText.get("column").asInt()).isEqualTo(4);

        JsonNode queryRows = json.valueToTree(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.QUERY_ROWS, 10_000, "s1"));
        assertThat(queryRows.propertyNames()).containsExactlyInAnyOrder("limit", "max", "sourceId");
    }

    private static List<String> names(Enum<?>[] values) {
        return Stream.of(values).map(Enum::name).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> node, String... keys) {
        for (String key : keys) {
            node = (Map<String, Object>) node.get(key);
        }
        return node;
    }
}
