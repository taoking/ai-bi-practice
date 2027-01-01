package org.aibi;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.aibi.common.security.CurrentUser;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.SortWhitelist;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.FieldValues;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spec.TableMode;
import org.aibi.report.render.ReportResult;
import org.aibi.report.template.ReportTemplate;
import org.junit.jupiter.api.Test;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springdoc.core.utils.SpringDocUtils;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpEntity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.PostMapping;

import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Discriminator;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exports the implemented API as {@code target/openapi-actual.json} for the contract diff check
 * (架构 §5.2, #37). springdoc is a test-scoped dependency, so production has no {@code /v3/api-docs}.
 *
 * <p>{@code /error} is the servlet error dispatch target ({@code ApiErrorController}), not an API
 * operation of the contract, so it is excluded from the export.
 *
 * <p>The springdoc properties only make the export describe what the controllers actually bind;
 * {@link CsrfToken} and the {@link CurrentUser} principal are resolved by Spring Security, not sent by
 * clients; {@link PageQuery} is built by
 * {@code PageQueryArgumentResolver} from the raw query parameters that {@link PageQueryParams} lists. The cells of
 * {@link QueryResult#rows()} are {@code Object} to Java; {@link ApiDocsAccess#queryResultCells()} gives them the type
 * that {@code RowsSerializer} actually writes ({@code CellValue} in openapi.yaml). Likewise, chart request/response
 * {@code spec} fields are declared as Jackson 3 {@link JsonNode} so invalid specs reach the spec validator as 422
 * instead of failing MVC binding as 400 (架构 §2.6.2); {@link ApiDocsAccess#chartSpecSchema()} describes them as the
 * {@code ChartSpec} discriminated union actually parsed by {@code ChartSpecParser}.
 * {@link ApiDocsAccess#reportTemplateSchema()} does the same for the {@code template} of reports.
 *
 * <p>The application's security chain denies everything outside {@code /api/**}; {@link ApiDocsAccess}
 * opens {@code /v3/api-docs} in this test only (production has neither springdoc nor this chain).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "springdoc.paths-to-exclude=/error",
        // request records share simple names (UserRequests.Create, DatasourceRequests.Create)
        "springdoc.use-fqn=true",
        // PageQuery is bound from page/size/sort/q, not one object parameter
        "springdoc.default-flat-param-object=true",
        "springdoc.default-produces-media-type=application/json"
})
@Import({TestcontainersConfig.class, OpenApiExportIT.ApiDocsAccess.class})
class OpenApiExportIT {

    static final Path EXPORT = Path.of("target", "openapi-actual.json");
    /** openapi.yaml {@code CellValue}: what {@code RowsSerializer} writes for a cell (PRD US-24). */
    static final List<String> CELL_TYPES = List.of("string", "number", "boolean", "null");
    /** openapi.yaml {@code ScalarValue}: filter values inside {@code ChartSpec}. */
    static final List<String> SCALAR_TYPES = List.of("string", "number", "boolean");

    /** Its {@code value} is a raw {@link JsonNode}, to tell a missing value from {@code null}. */
    static final String CROSS_FILTER_SELECTION = "org.aibi.dashboard.DashboardRequests.CrossFilterSelectionInput";

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @LocalServerPort
    int port;

    @Test
    void exportsTheImplementedApi() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v3/api-docs")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode api = JsonMapper.builder().build().readTree(response.body());
        assertThat(api.get("openapi").asString()).startsWith("3.");
        assertThat(api.at("/paths/~1api~1health/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1csrf/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1login/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1logout/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1auth~1me/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1users~1options/get/parameters").findValuesAsString("name"))
                .containsExactlyInAnyOrder("page", "size", "q");
        assertThat(api.at("/paths/~1api~1datasources~1{id}~1access/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1datasources~1{id}~1access/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1datasets~1sql/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1datasets~1sql~1dry-run/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1datasets~1{id}~1sql/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1datasets~1{id}~1fields~1{fieldId}~1values/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1preview/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1preview~1sql/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}/delete").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}~1data/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}~1sql/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}~1visibility/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1charts~1{id}~1visibility/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}/delete").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}~1visibility/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}~1visibility/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}~1charts~1{chartId}~1data/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}~1charts~1{chartId}~1sql/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1dashboards~1{id}~1filters~1{filterId}~1values/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1preview/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1preview~1sql/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}/put").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}/delete").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1template/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1publish/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1unpublish/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1render/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1sql/post").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1visibility/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1api~1reports~1{id}~1visibility/put").isMissingNode()).isFalse();
        JsonNode chartFile = api.at("/paths/~1api~1charts~1{id}~1export/post/responses/200/content");
        assertThat(chartFile.propertyNames()).containsExactly(XLSX);
        assertThat(chartFile.get(XLSX).at("/schema/format").asString()).isEqualTo("binary");
        JsonNode cardFile = api.at("/paths/~1api~1dashboards~1{id}~1charts~1{chartId}~1export/post/responses/200/content");
        assertThat(cardFile.propertyNames()).containsExactly(XLSX);
        assertThat(cardFile.get(XLSX).at("/schema/format").asString()).isEqualTo("binary");
        JsonNode exportedFile = api.at("/paths/~1api~1reports~1{id}~1export/post/responses/200/content");
        assertThat(exportedFile.propertyNames()).containsExactly(XLSX);
        assertThat(exportedFile.get(XLSX).at("/schema/format").asString()).isEqualTo("binary");
        JsonNode uploadedFile = api.at("/paths/~1api~1reports~1template-import/post/requestBody/content");
        assertThat(uploadedFile.propertyNames()).containsExactly(XLSX);
        assertThat(uploadedFile.get(XLSX).at("/schema/format").asString()).isEqualTo("binary");
        assertThat(api.at("/paths/~1api~1reports~1{id}~1parameters~1{parameterId}~1values/get").isMissingNode())
                .isFalse();
        assertThat(api.at("/paths/~1api~1audit-logs/get").isMissingNode()).isFalse();
        assertThat(api.at("/paths/~1error").isMissingNode()).isTrue();
        int operationCount = 0;
        for (JsonNode pathItem : api.get("paths")) {
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                if (pathItem.has(method)) {
                    operationCount++;
                }
            }
        }
        assertThat(operationCount).isEqualTo(77);
        for (Class<?> rows : List.of(QueryResult.class, PivotTotals.class)) {
            JsonNode cell = api.at("/components/schemas/" + rows.getName() + "/properties/rows/items/items/type");
            assertThat(cell.isArray()).as("%s cell type: %s", rows.getSimpleName(), cell).isTrue();
            assertThat(cell.values().stream().map(JsonNode::asString).toList()).containsExactlyElementsOf(CELL_TYPES);
        }
        JsonNode reportCellValue = api.at("/components/schemas/" + ReportResult.Cell.class.getCanonicalName()
                + "/properties/value/type");
        assertThat(reportCellValue.isArray()).as("ReportResult.Cell value type: %s", reportCellValue).isTrue();
        assertThat(reportCellValue.values().stream().map(JsonNode::asString).toList())
                .containsExactlyElementsOf(CELL_TYPES);
        JsonNode selected = api.at("/components/schemas/" + CROSS_FILTER_SELECTION + "/properties/value/type");
        assertThat(selected.isArray()).as("cross filter value type: %s", selected).isTrue();
        assertThat(selected.values().stream().map(JsonNode::asString).toList()).containsExactlyElementsOf(CELL_TYPES);
        JsonNode scalar = api.at("/components/schemas/" + FieldValues.class.getName() + "/properties/values/items/type");
        assertThat(scalar.isArray()).as("FieldValues scalar type: %s", scalar).isTrue();
        assertThat(scalar.values().stream().map(JsonNode::asString).toList()).containsExactlyElementsOf(SCALAR_TYPES);
        for (String[] cellArray : List.of(
                new String[]{"org.aibi.dashboard.DashboardFilter", "defaultValues"},
                new String[]{"org.aibi.dashboard.DashboardRequests.FilterInput", "defaultValues"},
                new String[]{"org.aibi.dashboard.DashboardRequests.FilterValueInput", "values"})) {
            JsonNode itemTypes = api.at("/components/schemas/" + cellArray[0] + "/properties/" + cellArray[1]
                    + "/items/type");
            assertThat(itemTypes.isArray()).as("%s.%s cell type: %s", cellArray[0], cellArray[1], itemTypes).isTrue();
            assertThat(itemTypes.values().stream().map(JsonNode::asString).toList())
                    .containsExactlyElementsOf(CELL_TYPES);
        }
        assertThat(api.at("/components/schemas/ChartSpec/oneOf")).hasSize(6);
        assertThat(api.at("/components/schemas/ReportTemplate/properties/cells/items/properties/content/oneOf"))
                .hasSize(6);
        assertThat(api.at("/components/schemas/ReportTemplate/properties/sources/items/properties/links/items/$ref")
                .asString()).isEqualTo("#/components/schemas/ReportSourceLink");
        assertThat(api.at("/components/schemas/org.aibi.report.ReportResponse/properties/parameters/items/$ref")
                .asString()).isEqualTo("#/components/schemas/org.aibi.report.ReportResponse.ParameterSummary");
        assertThat(api.at("/components/schemas/org.aibi.report.ReportRequests.Preview/properties/parameters/$ref")
                .asString()).isEqualTo("#/components/schemas/ReportParameterValues");
        assertThat(api.at("/components/schemas/org.aibi.report.ReportRequests.Render/properties/parameters/$ref")
                .asString()).isEqualTo("#/components/schemas/ReportParameterValues");
        assertThat(response.body()).doesNotContain("tools.jackson.databind.JsonNode");

        Files.createDirectories(EXPORT.getParent());
        Files.writeString(EXPORT, response.body());
    }

    /**
     * The query parameters behind {@link PageQuery} as clients send them (PRD §2.6). Hand-written:
     * keep it in step with {@code PageQueryArgumentResolver}, which springdoc cannot see.
     */
    record PageQueryParams(Integer page, Integer size, String sort, String q) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @SuppressWarnings({"rawtypes", "unchecked"})
    static class ApiDocsAccess {

        private static final List<String> CHART_SPEC_HOLDERS = List.of(
                "org.aibi.chart.ChartRequests.Create",
                "org.aibi.chart.ChartRequests.Update",
                "org.aibi.chart.ChartRequests.Preview",
                "org.aibi.chart.ChartResponse");

        private static final List<String> REPORT_TEMPLATE_HOLDERS = List.of(
                "org.aibi.report.ReportRequests.Create",
                "org.aibi.report.ReportRequests.Update",
                "org.aibi.report.ReportRequests.Preview",
                "org.aibi.report.ReportResponse.TemplateDetail");

        static {
            SpringDocUtils.getConfig()
                    .addRequestWrapperToIgnore(CsrfToken.class)
                    .addRequestWrapperToIgnore(CurrentUser.class)
                    .addRequestWrapperToIgnore(HttpEntity.class)
                    .replaceParameterObjectWithClass(PageQuery.class, PageQueryParams.class);
        }

        /** {@link PageQueryParams} has a {@code sort} for every list; a fixed order takes none. */
        @Bean
        OperationCustomizer fixedSort() {
            return (operation, handler) -> {
                for (MethodParameter parameter : handler.getMethodParameters()) {
                    SortWhitelist whitelist = parameter.getParameterAnnotation(SortWhitelist.class);
                    if (whitelist != null && whitelist.fixed()) {
                        operation.getParameters().removeIf(documented -> "sort".equals(documented.getName()));
                    }
                }
                return operation;
            };
        }

        /**
         * {@code List<List<Object>>} gives the cells an empty schema; they are the JSON types of
         * {@code CellValue}. Hand-written: keep it in step with {@code RowsSerializer}.
         */
        @Bean
        OpenApiCustomizer queryResultCells() {
            return api -> {
                for (Class<?> rows : List.of(QueryResult.class, PivotTotals.class)) {
                    Schema<?> result = api.getComponents().getSchemas().get(rows.getName());
                    if (result != null) {
                        Schema<?> row = result.getProperties().get("rows").getItems();
                        row.setItems(new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)));
                    }
                }
                Schema<?> selection = api.getComponents().getSchemas().get(CROSS_FILTER_SELECTION);
                if (selection != null) {
                    selection.getProperties().put("value", new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)));
                }
                Schema<?> reportCell = api.getComponents().getSchemas().get(ReportResult.Cell.class.getCanonicalName());
                if (reportCell != null && reportCell.getProperties() != null) {
                    reportCell.getProperties().put("value", new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)));
                }
                Schema<?> fieldValues = api.getComponents().getSchemas().get(FieldValues.class.getName());
                if (fieldValues != null) {
                    fieldValues.getProperties().get("values")
                            .setItems(new JsonSchema().types(new LinkedHashSet<>(SCALAR_TYPES)));
                }
                for (String[] cellArray : List.of(
                        new String[]{"org.aibi.dashboard.DashboardFilter", "defaultValues"},
                        new String[]{"org.aibi.dashboard.DashboardRequests.FilterInput", "defaultValues"},
                        new String[]{"org.aibi.dashboard.DashboardRequests.FilterValueInput", "values"})) {
                    Schema<?> schema = api.getComponents().getSchemas().get(cellArray[0]);
                    if (schema != null && schema.getProperties() != null
                            && schema.getProperties().containsKey(cellArray[1])) {
                        schema.getProperties().get(cellArray[1])
                                .setItems(new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)));
                    }
                }
            };
        }

        /** springdoc takes an {@link HttpEntity} parameter for query parameters; it is a file sent as the body. */
        @Bean
        OperationCustomizer uploadedFile() {
            return (operation, handler) -> {
                PostMapping post = handler.getMethodAnnotation(PostMapping.class);
                if (post != null && Arrays.asList(handler.getMethod().getParameterTypes()).contains(HttpEntity.class)) {
                    Content content = new Content();
                    for (String type : post.consumes()) {
                        content.addMediaType(type, new MediaType().schema(stringSchema()));
                    }
                    operation.setRequestBody(new RequestBody().required(true).content(content));
                }
                return operation;
            };
        }

        /** springdoc takes a {@code byte[]} body for Base64 text; it is the file itself. */
        @Bean
        OpenApiCustomizer files() {
            return api -> api.getPaths().values().stream().flatMap(path -> path.readOperations().stream())
                    .flatMap(operation -> Stream.concat(
                            Stream.ofNullable(operation.getRequestBody()).map(RequestBody::getContent),
                            operation.getResponses().values().stream().map(ApiResponse::getContent)))
                    .filter(content -> content != null && content.containsKey(XLSX))
                    .forEach(content -> content.get(XLSX).getSchema().setFormat("binary"));
        }

        /**
         * Chart endpoints receive/return {@code spec} as raw {@link JsonNode} so invalid specs are handled as 422
         * {@code CHART_SPEC_INVALID} (架构 §2.6.2). Replace the reflected {@code JsonNode} schema with the actual
         * {@code ChartSpec} union accepted and produced by {@code ChartSpecParser} / {@link ChartSpec}.
         */
        @Bean
        @SuppressWarnings({"rawtypes", "unchecked"})
        OpenApiCustomizer chartSpecSchema() {
            return api -> {
                Map<String, Schema> schemas = api.getComponents().getSchemas();
                if (schemas == null) {
                    return;
                }
                schemas.put("TableChartSpec", tableChartSpec());
                schemas.put("BarChartSpec", barChartSpec());
                schemas.put("LineChartSpec", lineChartSpec());
                schemas.put("KpiChartSpec", kpiChartSpec());
                schemas.put("PieChartSpec", pieChartSpec());
                schemas.put("PivotChartSpec", pivotChartSpec());

                Map<String, String> mapping = new LinkedHashMap<>();
                mapping.put("TABLE", "#/components/schemas/TableChartSpec");
                mapping.put("BAR", "#/components/schemas/BarChartSpec");
                mapping.put("LINE", "#/components/schemas/LineChartSpec");
                mapping.put("KPI", "#/components/schemas/KpiChartSpec");
                mapping.put("PIE", "#/components/schemas/PieChartSpec");
                mapping.put("PIVOT", "#/components/schemas/PivotChartSpec");

                Schema<?> chartSpec = new JsonSchema()
                        .oneOf(List.of(
                                ref("TableChartSpec"),
                                ref("BarChartSpec"),
                                ref("LineChartSpec"),
                                ref("KpiChartSpec"),
                                ref("PieChartSpec"),
                                ref("PivotChartSpec")))
                        .discriminator(new Discriminator().propertyName("chartType").mapping(mapping));
                schemas.put("ChartSpec", chartSpec);

                for (String holder : CHART_SPEC_HOLDERS) {
                    Schema<?> schema = schemas.get(holder);
                    if (schema != null && schema.getProperties() != null && schema.getProperties().containsKey("spec")) {
                        schema.getProperties().put("spec", ref("ChartSpec"));
                    }
                }
                schemas.remove(JsonNode.class.getName());
            };
        }

        /**
         * {@code template} is a raw {@link JsonNode} too (架构 §2.15.1). Hand-written: keep it in step with
         * {@code TemplateParser}, which refuses every field not named here.
         */
        @Bean
        OpenApiCustomizer reportTemplateSchema() {
            return api -> {
                Map<String, Schema> schemas = api.getComponents().getSchemas();
                if (schemas == null) {
                    return;
                }
                schemas.put("ReportTextLiteralPart", closedObject(Map.of(
                        "type", stringSchema(),
                        "text", stringSchema()), List.of("type", "text")));
                schemas.put("ReportTextParameterPart", closedObject(Map.of(
                        "type", stringSchema(),
                        "parameterId", stringSchema()), List.of("type", "parameterId")));
                Map<String, String> textPartMapping = new LinkedHashMap<>();
                textPartMapping.put("LITERAL", "#/components/schemas/ReportTextLiteralPart");
                textPartMapping.put("PARAMETER", "#/components/schemas/ReportTextParameterPart");
                schemas.put("ReportTextPart", new JsonSchema()
                        .oneOf(List.of(ref("ReportTextLiteralPart"), ref("ReportTextParameterPart")))
                        .discriminator(new Discriminator().propertyName("type").mapping(textPartMapping)));

                schemas.put("ReportTextContent", reportContent(Map.of(
                        "text", stringSchema(),
                        "parts", arrayOf(ref("ReportTextPart"))), List.of("text")));
                schemas.put("ReportGroupContent", reportBoundContent(Map.of("timeGrain", enumSchema(TimeGrain.values()),
                        "direction", enumSchema(SortDirection.values())), List.of()));
                schemas.put("ReportDetailContent", reportBoundContent(Map.of("sorts", arrayOf(closedObject(
                        Map.of("fieldId", intSchema(), "direction", enumSchema(SortDirection.values())),
                        List.of("fieldId", "direction")))), List.of()));
                schemas.put("ReportValueContent", reportBoundContent(Map.of(), List.of()));
                schemas.put("ReportAggregateContent", reportBoundContent(
                        Map.of("aggregation", enumSchema(Aggregation.values())), List.of("aggregation")));
                schemas.put("ReportFormulaContent", reportContent(Map.of("expression", stringSchema()),
                        List.of("expression")));
                // Not accepted yet: the parser refuses links (#590).
                schemas.put("ReportSourceLink", closedObject(Map.of("fieldId", intSchema(), "cellId", stringSchema()),
                        List.of("fieldId", "cellId")));
                schemas.put("ReportFixedParameterDefault", closedObject(Map.of(
                        "mode", stringSchema(),
                        "value", new JsonSchema().oneOf(List.of(
                                new JsonSchema().types(new LinkedHashSet<>(SCALAR_TYPES)),
                                arrayOf(new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES)))))),
                        List.of("mode", "value")));
                schemas.put("ReportRelativeParameterDefault", closedObject(Map.of(
                        "mode", stringSchema(),
                        "preset", stringEnum(List.of("TODAY", "YESTERDAY", "THIS_MONTH", "LAST_MONTH",
                                "THIS_YEAR", "LAST_YEAR", "LAST_7_DAYS", "LAST_30_DAYS"))),
                        List.of("mode", "preset")));
                Map<String, String> defaultMapping = new LinkedHashMap<>();
                defaultMapping.put("FIXED", "#/components/schemas/ReportFixedParameterDefault");
                defaultMapping.put("RELATIVE", "#/components/schemas/ReportRelativeParameterDefault");
                schemas.put("ReportParameterDefault", new JsonSchema()
                        .oneOf(List.of(ref("ReportFixedParameterDefault"), ref("ReportRelativeParameterDefault")))
                        .discriminator(new Discriminator().propertyName("mode").mapping(defaultMapping)));
                schemas.put("ReportParameterValues", new JsonSchema()
                        .types(new LinkedHashSet<>(List.of("object")))
                        .additionalProperties(new JsonSchema().oneOf(List.of(
                                new JsonSchema().types(new LinkedHashSet<>(SCALAR_TYPES)),
                                arrayOf(new JsonSchema().types(new LinkedHashSet<>(CELL_TYPES))),
                                new JsonSchema().types(new LinkedHashSet<>(List.of("null")))))));
                // Neither page nor the styles from bold on are accepted yet: the parser refuses them (#610).
                schemas.put("ReportBorder", closedObject(Map.of(
                        "style", enumSchema(ReportTemplate.BorderStyle.values()),
                        "color", stringSchema()), List.of("style")));
                schemas.put("ReportBorders", closedObject(Map.of(
                        "top", ref("ReportBorder"),
                        "right", ref("ReportBorder"),
                        "bottom", ref("ReportBorder"),
                        "left", ref("ReportBorder")), List.of()));
                schemas.put("ReportPageMargins", closedObject(Map.of(
                        "top", intSchema(),
                        "right", intSchema(),
                        "bottom", intSchema(),
                        "left", intSchema()), List.of("top", "right", "bottom", "left")));
                schemas.put("ReportHeaderRows", closedObject(Map.of(
                        "mode", stringEnum(List.of("AUTO", "NONE", "ROWS")),
                        "from", intSchema(),
                        "to", intSchema()), List.of("mode")));
                schemas.put("ReportPageSettings", closedObject(Map.of(
                        "paper", enumSchema(ReportTemplate.Paper.values()),
                        "orientation", enumSchema(ReportTemplate.Orientation.values()),
                        "margins", ref("ReportPageMargins"),
                        "headerRows", ref("ReportHeaderRows")), List.of()));
                Schema template = reportTemplate();
                schemas.put("ReportTemplate", template);
                Schema<?> imported = schemas.get("org.aibi.report.imports.ReportTemplateImport");
                for (String part : List.of("cells", "columnWidths")) {
                    imported.getProperties().put(part, (Schema) template.getProperties().get(part));
                }
                for (String holder : REPORT_TEMPLATE_HOLDERS) {
                    Schema<?> schema = schemas.get(holder);
                    if (schema != null && schema.getProperties() != null
                            && schema.getProperties().containsKey("template")) {
                        schema.getProperties().put("template", ref("ReportTemplate"));
                    }
                }
                Schema<?> paramSummary = schemas.get("org.aibi.report.ReportResponse.ParameterSummary");
                if (paramSummary != null && paramSummary.getProperties() != null) {
                    paramSummary.getProperties().put("defaultValue", ref("ReportParameterDefault"));
                }
                for (String holder : List.of(
                        "org.aibi.report.ReportRequests.Preview",
                        "org.aibi.report.ReportRequests.Render")) {
                    Schema<?> schema = schemas.get(holder);
                    if (schema != null && schema.getProperties() != null
                            && schema.getProperties().containsKey("parameters")) {
                        schema.getProperties().put("parameters", ref("ReportParameterValues"));
                    }
                }
                Schema<?> renderRequest = schemas.get("org.aibi.report.ReportRequests.Render");
                if (renderRequest != null) {
                    renderRequest.types(new LinkedHashSet<>(List.of("object")));
                }
                Schema<?> reportResult = schemas.get(ReportResult.class.getName());
                if (reportResult != null && reportResult.getProperties() != null
                        && reportResult.getProperties().containsKey("columnWidths")) {
                    reportResult.getProperties().get("columnWidths")
                            .setItems(new JsonSchema().types(new LinkedHashSet<>(List.of("integer", "null"))));
                }
                // Those of a result that the contract shares with the template.
                for (Class<?> closed : List.of(ReportTemplate.NumberFormat.class, ReportTemplate.Borders.class,
                        ReportTemplate.Border.class, ReportResult.Margins.class)) {
                    Schema<?> schema = schemas.get(closed.getCanonicalName());
                    if (schema != null) {
                        schema.setAdditionalProperties(false);
                    }
                }
            };
        }

        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        SecurityFilterChain apiDocs(HttpSecurity http) throws Exception {
            return http.securityMatcher("/v3/api-docs/**")
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .build();
        }

        private static Schema ref(String name) {
            return new Schema<>().$ref("#/components/schemas/" + name);
        }

        private static Schema tableChartSpec() {
            Schema options = objectSchema(Map.of("pageSize", intEnum(List.of(20, 50, 100))), List.of());
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("mode", enumSchema(TableMode.values()));
            props.put("columns", arrayOf(columnRefSchema()));
            props.put("dimensions", arrayOf(dimensionSchema()));
            props.put("measures", arrayOf(measureSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("sorts", arrayOf(sortSchema()));
            props.put("limit", intSchema());
            props.put("options", options);
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "mode"));
        }

        private static Schema barChartSpec() {
            Map<String, Schema> optProps = new LinkedHashMap<>();
            optProps.put("orientation", enumSchema(ChartSpec.BarOrientation.values()));
            optProps.put("stacking", enumSchema(ChartSpec.BarStacking.values()));
            optProps.put("showLegend", boolSchema());
            optProps.put("showLabels", boolSchema());
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("dimensions", arrayOf(dimensionSchema()));
            props.put("measures", arrayOf(measureSchema()));
            props.put("series", arrayOf(dimensionSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("sorts", arrayOf(sortSchema()));
            props.put("limit", intSchema());
            props.put("options", objectSchema(optProps, List.of()));
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "dimensions", "measures"));
        }

        private static Schema lineChartSpec() {
            Map<String, Schema> optProps = new LinkedHashMap<>();
            optProps.put("area", boolSchema());
            optProps.put("stacked", boolSchema());
            optProps.put("smooth", boolSchema());
            optProps.put("showPoints", boolSchema());
            optProps.put("showLegend", boolSchema());
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("dimensions", arrayOf(dimensionSchema()));
            props.put("measures", arrayOf(measureSchema()));
            props.put("series", arrayOf(dimensionSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("sorts", arrayOf(sortSchema()));
            props.put("limit", intSchema());
            props.put("options", objectSchema(optProps, List.of()));
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "dimensions", "measures"));
        }

        private static Schema kpiChartSpec() {
            Schema target = new JsonSchema().types(new LinkedHashSet<>(List.of("number", "null")));
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("measures", arrayOf(measureSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("limit", intSchema());
            props.put("options", objectSchema(Map.of("target", target), List.of()));
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "measures"));
        }

        private static Schema pieChartSpec() {
            Map<String, Schema> optProps = new LinkedHashMap<>();
            optProps.put("donut", boolSchema());
            optProps.put("showPercent", boolSchema());
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("dimensions", arrayOf(dimensionSchema()));
            props.put("measures", arrayOf(measureSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("limit", intSchema());
            props.put("options", objectSchema(optProps, List.of()));
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "dimensions", "measures"));
        }

        /** Written by hand like the other specs: {@code ChartSpecParser} reads the JSON itself, no model has this shape. */
        private static Schema pivotChartSpec() {
            Map<String, Schema> optProps = new LinkedHashMap<>();
            optProps.put("showRowTotals", boolSchema());
            optProps.put("showColumnTotals", boolSchema());
            optProps.put("showGrandTotal", boolSchema());
            optProps.put("showSubtotals", boolSchema());
            optProps.put("pageSize", intEnum(List.of(20, 50, 100)));
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("specVersion", intSchema());
            props.put("chartType", stringSchema());
            props.put("datasetId", intSchema());
            props.put("dimensions", arrayOf(dimensionSchema()));
            props.put("measures", arrayOf(measureSchema()));
            props.put("series", arrayOf(dimensionSchema()));
            props.put("filters", arrayOf(filterSchema()));
            props.put("sorts", arrayOf(sortSchema()));
            props.put("limit", intSchema());
            props.put("options", objectSchema(optProps, List.of()));
            return objectSchema(props, List.of("specVersion", "chartType", "datasetId", "dimensions", "measures"));
        }

        private static Schema reportTemplate() {
            Schema optionSource = closedObject(Map.of("datasetId", intSchema(), "fieldId", intSchema()),
                    List.of("datasetId", "fieldId"));
            Map<String, Schema> paramProps = new LinkedHashMap<>();
            paramProps.put("id", stringSchema());
            paramProps.put("name", stringSchema());
            paramProps.put("type", stringEnum(List.of("SINGLE_SELECT", "MULTI_SELECT", "DATE_RANGE", "MONTH")));
            paramProps.put("valueType", stringEnum(List.of("STRING", "INTEGER", "DECIMAL", "BOOLEAN")));
            paramProps.put("required", boolSchema());
            paramProps.put("optionSource", optionSource);
            paramProps.put("defaultValue", ref("ReportParameterDefault"));
            Schema parameter = closedObject(paramProps, List.of("id", "name", "type"));

            Schema columnWidth = closedObject(Map.of("column", intSchema(), "width", intSchema()),
                    List.of("column", "width"));

            Schema dateOffset = closedObject(Map.of(
                    "unit", stringEnum(List.of("DAY", "MONTH", "YEAR")),
                    "amount", intSchema()), List.of("unit", "amount"));
            Map<String, Schema> filterProps = new LinkedHashMap<>();
            filterProps.put("fieldId", intSchema());
            filterProps.put("operator", enumSchema(FilterOperator.values()));
            filterProps.put("values", arrayOf(new JsonSchema().types(new LinkedHashSet<>(SCALAR_TYPES))));
            filterProps.put("parameterId", stringSchema());
            filterProps.put("dateOffset", dateOffset);
            Schema filter = closedObject(filterProps, List.of("fieldId", "operator"));

            Schema source = closedObject(Map.of("id", stringSchema(), "name", stringSchema(), "datasetId", intSchema(),
                    "filters", arrayOf(filter), "links", arrayOf(ref("ReportSourceLink"))),
                    List.of("id", "name", "datasetId"));

            Map<String, String> mapping = new LinkedHashMap<>();
            mapping.put("TEXT", "#/components/schemas/ReportTextContent");
            mapping.put("GROUP", "#/components/schemas/ReportGroupContent");
            mapping.put("DETAIL", "#/components/schemas/ReportDetailContent");
            mapping.put("VALUE", "#/components/schemas/ReportValueContent");
            mapping.put("AGGREGATE", "#/components/schemas/ReportAggregateContent");
            mapping.put("FORMULA", "#/components/schemas/ReportFormulaContent");
            Schema content = new JsonSchema()
                    .oneOf(List.of(ref("ReportTextContent"), ref("ReportGroupContent"), ref("ReportDetailContent"),
                            ref("ReportValueContent"), ref("ReportAggregateContent"), ref("ReportFormulaContent")))
                    .discriminator(new Discriminator().propertyName("type").mapping(mapping));
            Schema parent = closedObject(Map.of("mode", enumSchema(ReportTemplate.Parent.Mode.values()),
                    "cellId", stringSchema()), List.of("mode"));
            Schema numberFormat = closedObject(Map.of(
                    "type", enumSchema(ReportTemplate.NumberFormatType.values()),
                    "decimals", intSchema(),
                    "grouping", boolSchema()), List.of("type"));
            Schema cellStyle = closedObject(Map.of(
                    "numberFormat", numberFormat,
                    "align", enumSchema(ReportTemplate.TextAlign.values()),
                    "bold", boolSchema(),
                    "italic", boolSchema(),
                    "fontSize", intSchema(),
                    "color", stringSchema(),
                    "backgroundColor", stringSchema(),
                    "borders", ref("ReportBorders")), List.of());
            Schema conditionStyle = closedObject(Map.of(
                    "color", stringSchema(),
                    "backgroundColor", stringSchema(),
                    "bold", boolSchema()), List.of());
            Schema condition = closedObject(Map.of(
                    "operator", enumSchema(ReportTemplate.ConditionOperator.values()),
                    "values", arrayOf(new JsonSchema().types(new LinkedHashSet<>(List.of("number", "string")))),
                    "style", conditionStyle), List.of("operator", "style"));

            Map<String, Schema> cellProps = new LinkedHashMap<>();
            cellProps.put("id", stringSchema());
            cellProps.put("row", intSchema());
            cellProps.put("column", intSchema());
            cellProps.put("rowSpan", intSchema());
            cellProps.put("columnSpan", intSchema());
            cellProps.put("expand", stringEnum(List.of("DOWN", "RIGHT")));
            cellProps.put("leftParent", parent);
            cellProps.put("upParent", parent);
            cellProps.put("style", cellStyle);
            cellProps.put("conditions", arrayOf(condition));
            cellProps.put("content", content);
            Schema cell = closedObject(cellProps, List.of("id", "row", "column", "content"));

            Map<String, Schema> templateProps = new LinkedHashMap<>();
            templateProps.put("templateVersion", intSchema());
            templateProps.put("rowCount", intSchema());
            templateProps.put("columnCount", intSchema());
            templateProps.put("parameters", arrayOf(parameter));
            templateProps.put("columnWidths", arrayOf(columnWidth));
            templateProps.put("sources", arrayOf(source));
            templateProps.put("cells", arrayOf(cell));
            templateProps.put("page", ref("ReportPageSettings"));
            return closedObject(templateProps, List.of("templateVersion", "rowCount", "columnCount", "sources", "cells"));
        }

        private static Schema reportBoundContent(Map<String, Schema> more, List<String> moreRequired) {
            Map<String, Schema> props = new LinkedHashMap<>(more);
            props.put("sourceId", stringSchema());
            props.put("fieldId", intSchema());
            List<String> required = new ArrayList<>(List.of("sourceId", "fieldId"));
            required.addAll(moreRequired);
            return reportContent(props, required);
        }

        private static Schema reportContent(Map<String, Schema> more, List<String> moreRequired) {
            Map<String, Schema> props = new LinkedHashMap<>(more);
            props.put("type", stringSchema());
            List<String> required = new ArrayList<>(List.of("type"));
            required.addAll(moreRequired);
            return closedObject(props, required);
        }

        /** Unknown fields are refused. */
        private static Schema closedObject(Map<String, Schema> properties, List<String> required) {
            Schema schema = objectSchema(properties, required);
            schema.setAdditionalProperties(false);
            return schema;
        }

        private static Schema dimensionSchema() {
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("fieldId", intSchema());
            props.put("timeGrain", enumSchema(TimeGrain.values()));
            return objectSchema(props, List.of("fieldId"));
        }

        private static Schema measureSchema() {
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("fieldId", intSchema());
            props.put("aggregation", enumSchema(Aggregation.values()));
            return objectSchema(props, List.of("fieldId", "aggregation"));
        }

        private static Schema columnRefSchema() {
            return objectSchema(Map.of("fieldId", intSchema()), List.of("fieldId"));
        }

        private static Schema filterSchema() {
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("fieldId", intSchema());
            props.put("operator", enumSchema(FilterOperator.values()));
            props.put("values", arrayOf(new JsonSchema().types(new LinkedHashSet<>(SCALAR_TYPES))));
            return objectSchema(props, List.of("fieldId", "operator"));
        }

        private static Schema sortSchema() {
            Map<String, Schema> props = new LinkedHashMap<>();
            props.put("fieldId", intSchema());
            props.put("aggregation", enumSchema(Aggregation.values()));
            props.put("direction", enumSchema(SortDirection.values()));
            return objectSchema(props, List.of("fieldId", "direction"));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static Schema objectSchema(Map<String, Schema> properties, List<String> required) {
            Schema schema = new JsonSchema().types(new LinkedHashSet<>(List.of("object")));
            schema.setProperties(new LinkedHashMap<>(properties));
            if (!required.isEmpty()) {
                schema.setRequired(required);
            }
            return schema;
        }

        @SuppressWarnings("rawtypes")
        private static Schema arrayOf(Schema items) {
            return new JsonSchema().types(new LinkedHashSet<>(List.of("array"))).items(items);
        }

        @SuppressWarnings("rawtypes")
        private static Schema intSchema() {
            return new JsonSchema().types(new LinkedHashSet<>(List.of("integer")));
        }

        @SuppressWarnings("rawtypes")
        private static Schema stringSchema() {
            return new JsonSchema().types(new LinkedHashSet<>(List.of("string")));
        }

        @SuppressWarnings("rawtypes")
        private static Schema boolSchema() {
            return new JsonSchema().types(new LinkedHashSet<>(List.of("boolean")));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static Schema enumSchema(Enum<?>[] values) {
            return stringEnum(Arrays.stream(values).map(Enum::name).toList());
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static Schema stringEnum(List<String> values) {
            Schema schema = stringSchema();
            schema.setEnum(values);
            return schema;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static Schema intEnum(List<Integer> values) {
            Schema schema = intSchema();
            schema.setEnum(values);
            return schema;
        }
    }
}
