package org.aibi.report;

import static org.aibi.report.SampleExpectations.assertMatches;
import static org.aibi.report.SampleExpectations.conditionStyle;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Feature;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.ApiClient;
import org.aibi.support.SamplePg;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Conditions over HTTP on PostgreSQL, MySQL and MariaDB (openapi {@code ReportCondition}, 架构 §2.15.15). */
class ReportConditionIT extends SalesReportHttp {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String TABLE = "t670_values";
    private static final List<String> EFFECTS = List.of("color", "backgroundColor", "bold");

    // ---- the samples ---------------------------------------------------------------------------------

    static Stream<Arguments> samplesWithConditions() {
        return Templates.implementedSamples("valid").stream()
                .filter(sample -> sample.requires().contains(Feature.CONDITION))
                .flatMap(sample -> Stream.of(DatabaseKind.values()).map(kind -> Arguments.of(sample, kind)));
    }

    @Test
    void thereAreSamplesWithConditions() {
        assertThat(samplesWithConditions()).hasSizeGreaterThanOrEqualTo(5 * 3);
    }

    /** The preview, the saved report and the file; without the conditions all but the three effects is the same. */
    @ParameterizedTest
    @MethodSource("samplesWithConditions")
    void samplesWithConditionsShowWhatTheyExpect(Sample sample, DatabaseKind kind) throws Exception {
        JsonNode template = remapSample(sample.template(), sales(kind));

        JsonNode previewed = json(admin.send(preview(template)), 200);

        assertMatches(sample, previewed);
        assertRenderedAndExportedAlike(createPublished(template), previewed);

        ObjectNode without = (ObjectNode) template.deepCopy();
        without.get("cells").forEach(cell -> ((ObjectNode) cell).remove("conditions"));
        JsonNode plain = json(admin.send(preview(without)), 200);
        for (String part : List.of("rowCount", "columnCount", "page", "notices")) {
            assertThat(previewed.get(part)).as(part).isEqualTo(plain.get(part));
        }
        assertThat(cellsWithoutEffects(previewed)).isEqualTo(cellsWithoutEffects(plain));
    }

    /** Each cell with its style written out, but for what a condition can change. */
    private static List<JsonNode> cellsWithoutEffects(JsonNode result) {
        return result.get("cells").valueStream().map(cell -> {
            ObjectNode copy = (ObjectNode) cell.deepCopy();
            ObjectNode style = (ObjectNode) result.get("styles").get(cell.get("style").asInt()).deepCopy();
            EFFECTS.forEach(style::remove);
            return (JsonNode) copy.set("style", style);
        }).toList();
    }

    /** What administrators and viewers get is the preview; the file has its colors and no rules of its own. */
    private void assertRenderedAndExportedAlike(long report, JsonNode previewed) throws Exception {
        for (ApiClient client : List.of(admin, loginAs(insertUser(Role.VIEWER)))) {
            JsonNode rendered = json(client.send(render(report)), 200);
            for (String part : List.of("cells", "styles", "page", "notices")) {
                assertThat(rendered.get(part)).as(part).isEqualTo(previewed.get(part));
            }
            assertSameColors(export(client, report), rendered);
        }
    }

    private static void assertSameColors(XSSFSheet sheet, JsonNode rendered) {
        assertThat(sheet.getSheetConditionalFormatting().getNumConditionalFormattings()).isZero();
        for (JsonNode cell : rendered.get("cells")) {
            XSSFCellStyle actual = sheet.getRow(cell.get("row").asInt() - 1).getCell(cell.get("column").asInt() - 1)
                    .getCellStyle();
            Map<String, String> effects = new TreeMap<>();
            putColor(effects, "color", actual.getFont().getXSSFColor());
            putColor(effects, "backgroundColor", actual.getFillForegroundColorColor());
            if (actual.getFont().getBold()) {
                effects.put("bold", "true");
            }
            assertThat(effects).as("%s", cell).isEqualTo(conditionStyle(rendered, cell));
        }
    }

    private static void putColor(Map<String, String> effects, String key, XSSFColor color) {
        if (color != null && color.getARGBHex() != null) {
            effects.put(key, "#" + color.getARGBHex().substring(2));
        }
    }

    // ---- values from the database --------------------------------------------------------------------

    private static final String RED = "#C00000";
    private static final String GREEN = "#C6EFCE";
    private static final String YELLOW = "#FFEB9C";

    /**
     * Rows of details next to a merged group. NULL, the empty text, a text of spaces, 0, a negative number and the last of
     * 8 decimal places, as each database returns them.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void boundaryValuesOfDetailRowsAndMergedGroups(DatabaseKind kind) throws Exception {
        try {
            execute(kind, "CREATE TABLE sample." + TABLE
                    + " (id int, grp varchar(10), txt varchar(10), num decimal(20,8), qty int)");
            if (kind == DatabaseKind.POSTGRESQL) {
                execute(kind, "GRANT SELECT ON sample." + TABLE + " TO " + SamplePg.READER);
            }
            execute(kind, "INSERT INTO sample." + TABLE + " VALUES (1, 'a', '缺货', 100, 0), (2, 'a', '', 0, NULL), "
                    + "(3, 'a', NULL, NULL, -1), (4, 'b', ' ', -0.00000001, 1), (5, 'b', '缺货 ', 99.99999999, 2), "
                    + "(6, 'b', 'East', 100.00000001, 3)");
            SalesDataset values = insertTable(insertDatasource(kind), TABLE, "id INTEGER 编号", "grp STRING 组",
                    "txt STRING 文字", "num DECIMAL 数值", "qty INTEGER 数量");
            ObjectNode template = template(1, 5, values);
            String own = "{'color':'#1F4E79','italic':true}";
            addCell(template, 1, 1, "GROUP", values.field("grp"), "'direction':'ASC'", "DOWN", null,
                    when("EQ", "'b'", "'backgroundColor':'" + YELLOW + "'"));
            addCell(template, 1, 2, "DETAIL", values.field("id"),
                    "'sorts':[{'fieldId':" + values.field("id") + ",'direction':'ASC'}]", "DOWN", null, when("GTE", "6", "'bold':true"));
            addCell(template, 1, 3, "VALUE", values.field("txt"), null, null, own,
                    when("IS_EMPTY", "", "'backgroundColor':'" + YELLOW + "'"), when("EQ", "'缺货'", "'color':'" + RED + "'"),
                    when("CONTAINS", "' '", "'bold':true"));
            addCell(template, 1, 4, "VALUE", values.field("num"), null, null, own,
                    when("LT", "0", "'color':'" + RED + "'"), when("EQ", "0", "'bold':true"),
                    when("BETWEEN", "99.99999999,100", "'backgroundColor':'" + GREEN + "'"),
                    when("GT", "100", "'backgroundColor':'" + YELLOW + "'"));
            addCell(template, 1, 5, "VALUE", values.field("qty"), null, null, null,
                    when("NE", "0", "'color':'" + RED + "'"), when("IS_EMPTY", "", "'bold':true"));

            JsonNode previewed = json(admin.send(preview(template)), 200);

            String blue = "color=#1F4E79";
            String yellow = "backgroundColor=" + YELLOW;
            String green = "backgroundColor=" + GREEN;
            String red = "color=" + RED;
            Map<String, String> expected = new LinkedHashMap<>();
            IntFunction<List<String>> rows = i -> List.of(
                    List.of("{}", "{}", "{" + red + "}", "{" + green + ", " + blue + "}", "{}"),
                    List.of("-", "{}", "{" + yellow + ", " + blue + "}", "{bold=true, " + blue + "}", "{bold=true}"),
                    List.of("-", "{}", "{" + yellow + ", " + blue + "}", "{" + blue + "}", "{" + red + "}"),
                    List.of("{" + yellow + "}", "{}", "{bold=true, " + blue + "}", "{" + red + "}", "{" + red + "}"),
                    List.of("-", "{}", "{bold=true, " + blue + "}", "{" + green + ", " + blue + "}", "{" + red + "}"),
                    List.of("-", "{bold=true}", "{" + blue + "}", "{" + yellow + ", " + blue + "}", "{" + red + "}")).get(i);
            for (int row = 0; row < 6; row++) {
                for (int column = 0; column < 5; column++) {
                    if (!rows.apply(row).get(column).equals("-")) {
                        expected.put(TemplateParser.cellName(row + 1, column + 1), rows.apply(row).get(column));
                    }
                }
            }
            Map<String, String> actual = new LinkedHashMap<>();
            for (JsonNode cell : previewed.get("cells")) {
                actual.put(TemplateParser.cellName(cell.get("row").asInt(), cell.get("column").asInt()),
                        conditionStyle(previewed, cell).toString());
            }
            assertThat(actual).isEqualTo(expected);
            assertThat(previewed.at("/cells/0/rowSpan").asInt()).isEqualTo(3);
            // The empty text stays one in the answer.
            assertThat(previewed.get("cells").valueStream().filter(cell -> cell.get("column").asInt() == 3)
                    .map(cell -> cell.get("value").toString()))
                    .containsExactly("\"缺货\"", "\"\"", "null", "\" \"", "\"缺货 \"", "\"East\"");
            assertRenderedAndExportedAlike(createPublished(template), previewed);
        } finally {
            execute(kind, "DROP TABLE IF EXISTS sample." + TABLE);
        }
    }

    /** A text with a parameter is compared as shown. */
    @Test
    void aTextWithAParameterIsComparedAsShown() throws Exception {
        ObjectNode template = Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':1,'sources':[],
                 'parameters':[{'id':'p','name':'城市','type':'SINGLE_SELECT','valueType':'STRING','required':false,
                  'defaultValue':{'mode':'FIXED','value':'上海'}}],
                 'cells':[{'id':'t','row':1,'column':1,
                  'conditions':[{'operator':'EQ','values':['城市：北京'],'style':{'bold':true}}],
                  'content':{'type':'TEXT','text':'','parts':[{'type':'LITERAL','text':'城市：'},
                   {'type':'PARAMETER','parameterId':'p'}]}}]}""");

        assertThat(json(admin.send(preview(template)), 200).at("/styles/0").has("bold")).isFalse();
        JsonNode result = json(admin.send(request("/api/reports/preview")
                .POST(body(Map.of("template", template, "parameters", Map.of("p", "北京"))))), 200);
        assertThat(result.at("/cells/0/value").asString()).isEqualTo("城市：北京");
        assertThat(result.at("/styles/0/bold").asBoolean()).isTrue();
    }

    /** The whole answer, with the styles in the same order. */
    @Test
    void conditionsThatAreNeverMetChangeNothing() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        JsonNode plain = remapSample(sample("style-crosstab-every-copy.json").template(), sales);
        ObjectNode template = (ObjectNode) plain.deepCopy();
        int added = 0;
        for (JsonNode cell : template.get("cells")) {
            String type = cell.at("/content/type").asString();
            if (type.equals("AGGREGATE") || type.equals("TEXT")) {
                ((ObjectNode) cell).putArray("conditions").add(type.equals("TEXT")
                        ? when("EQ", "'没有这样的文字'", "'bold':true,'color':'" + RED + "'")
                        : when("LT", "-1000000000", "'bold':true,'color':'" + RED + "'"));
                added++;
            }
        }
        assertThat(added).isGreaterThan(3);

        ObjectNode expected = (ObjectNode) json(admin.send(preview(plain)), 200);
        ObjectNode actual = (ObjectNode) json(admin.send(preview(template)), 200);

        expected.remove("generatedAt");
        actual.remove("generatedAt");
        assertThat(actual).isEqualTo(expected);
    }

    // ---- who sees them -------------------------------------------------------------------------------

    /** The limit, met and not met, is in no answer to anybody but those who may read the template. */
    @Test
    void aViewerDoesNotLearnTheConditions() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        ObjectNode template = template(1, 2, sales);
        addCell(template, 1, 1, "AGGREGATE", sales.field("amount"), "'aggregation':'SUM'", null, null,
                when("LT", "-7654321.25", "'color':'#010203'"), when("GT", "-1234567.75", "'color':'" + RED + "'"));
        addCell(template, 1, 2, "AGGREGATE", sales.field("city"), "'aggregation':'COUNT_DISTINCT'", null, null,
                when("NE", "-7654321.25", "'bold':true"));
        long report = createPublished(template);
        String[] secrets = {"condition", "operator", "7654321", "1234567", "#010203"};
        assertThat(admin.send(get(report)).body()).contains(secrets);

        for (Role role : List.of(Role.VIEWER, Role.EDITOR)) {
            ApiClient other = loginAs(insertUser(role));
            HttpResponse<String> rendered = other.send(render(report));
            assertThat(json(rendered, 200).at("/styles/0/color").asString()).isEqualTo(RED);
            for (HttpRequest.Builder request : List.of(render(report), get(report), request("/api/reports").GET())) {
                HttpResponse<String> response = other.send(request);
                assertThat(response.statusCode()).isIn(200, 403);
                assertThat(response.body()).doesNotContainIgnoringCase(secrets);
            }
            HttpResponse<byte[]> file = other.send(exportRequest(report), HttpResponse.BodyHandlers.ofByteArray());
            try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file.body()))) {
                assertThat(workbook.getSheetAt(0).getCTWorksheet().xmlText()).doesNotContainIgnoringCase(secrets);
                assertThat(workbook.getStylesSource().getCTStylesheet().xmlText()).doesNotContain("010203");
            }
        }
    }

    // ---- what is refused -----------------------------------------------------------------------------

    /** Of each reason one, and a NUL character, which the database cannot store. */
    static List<String> refusedSamples() {
        return List.of("condition-value-nul.json", "condition-color-name.json", "condition-unknown-field.json",
                "condition-six-on-one-cell.json", "condition-over-500.json", "condition-on-date.json",
                "condition-number-contains.json", "condition-value-sixteen-digits.json");
    }

    /** By create, update and preview, and by render and export of what was stored without the check. */
    @ParameterizedTest
    @MethodSource("refusedSamples")
    void everyRequestRefusesTheSame(String file) throws Exception {
        Sample sample = Templates.sample("invalid", file);
        JsonNode template = remapSample(sample.template(), sales(DatabaseKind.POSTGRESQL));
        String name = uniqueName();
        ObjectNode good = (ObjectNode) template.deepCopy();
        good.get("cells").forEach(cell -> ((ObjectNode) cell).remove("conditions"));
        long report = json(admin.send(create(name, good)), 201).get("id").asLong();
        publish(report);

        List<HttpRequest.Builder> requests = new ArrayList<>(List.of(create(uniqueName(), template),
                update(report, name, template, 0), preview(template)));
        for (HttpRequest.Builder request : requests) {
            assertProblem(sample, assertRefused(admin, request, 422, "REPORT_INVALID"));
        }
        if (file.equals("condition-value-nul.json")) {
            return;
        }
        jdbc.sql("UPDATE report SET template = ?::jsonb WHERE id = ?").params(template.toString(), report).update();
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        for (HttpRequest.Builder request : List.of(render(report), exportRequest(report))) {
            assertProblem(sample, assertRefused(admin, request, 422, "REPORT_INVALID"));
            JsonNode masked = assertRefused(viewer, request, 422, "REPORT_INVALID");
            assertThat(masked.has("details")).isFalse();
            assertThat(masked.get("message").asString()).isEqualTo("报表需要所有者处理");
        }
    }

    private static void assertProblem(Sample sample, JsonNode error) {
        JsonNode problems = error.at("/details/problems");
        assertThat(problems).hasSize(1);
        for (String key : List.of("reason", "cellId", "path")) {
            assertThat(problems.get(0).get(key)).as(key).isEqualTo(sample.expect().get(key));
        }
    }

    /** Colors in upper case, in the order sent, the numbers as written. */
    @Test
    void whatIsStoredIsTheNormalForm() throws Exception {
        ObjectNode template = template(1, 1, sales(DatabaseKind.POSTGRESQL));
        addCell(template, 1, 1, "AGGREGATE", sales(DatabaseKind.POSTGRESQL).field("amount"), "'aggregation':'SUM'", null,
                null, when("BETWEEN", "1.50,20", "'color':'#c0ffee'"), when("IS_EMPTY", "", "'bold':true"));

        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();

        assertThat(admin.send(get(report)).body().replace(" ", "")).contains("[1.50,20]");
        assertThat(json(admin.send(get(report)), 200).at("/template/cells/0/conditions")).isEqualTo(JSON.readTree("""
                [{"operator":"BETWEEN","values":[1.50,20],"style":{"color":"#C0FFEE"}},
                 {"operator":"IS_EMPTY","style":{"bold":true}}]"""));
    }

    // ---- the limits ----------------------------------------------------------------------------------

    /** 2000 cells with colors of their own and 500 conditions: about 2500 styles in the file. */
    @Test
    void twoThousandColoredCellsWith500Conditions() throws Exception {
        ObjectNode template = largeTemplate(2000, false);
        assertThat(bytes(template)).isBetween(300_000, 512 * 1024);

        JsonNode result = saveRenderAndExport("2000 cells, colors, 500 conditions", template);

        assertThat(result.at("/page/gridLines").asBoolean()).isTrue();
        assertThat(result.get("styles").size()).isBetween(2200, 2500);
    }

    /** As many cells with all of borders, colors and bold as 512 KB hold, and 500 conditions. */
    @Test
    void asManyFullyStyledCellsAsFitWith500Conditions() throws Exception {
        int low = 500;
        int high = 2000;
        while (high - low > 1) {
            int middle = (low + high) / 2;
            if (fits(largeTemplate(middle, true))) {
                low = middle;
            } else {
                high = middle;
            }
        }
        ObjectNode template = largeTemplate(low, true);
        assertThat(bytes(template)).isBetween(511 * 1024, 512 * 1024);

        JsonNode result = saveRenderAndExport(low + " cells, colors, bold, borders, 500 conditions", template);

        assertThat(result.at("/page/gridLines").asBoolean()).isFalse();
        assertThat(result.get("styles").size()).isBetween(low + 200, low + 500);
        ObjectNode oneMore = largeTemplate(low + 1, true);
        for (HttpRequest.Builder request : List.of(create(uniqueName(), oneMore), preview(oneMore))) {
            assertThat(assertRefused(admin, request, 422, "REPORT_TOO_LARGE").at("/details/limit").asString())
                    .isEqualTo("TEMPLATE_BYTES");
        }
    }

    private static boolean fits(JsonNode template) {
        try {
            Templates.normalized(template);
            return true;
        } catch (ApiException e) {
            return false;
        }
    }

    private static int bytes(JsonNode template) {
        return JSON.writeValueAsBytes(Templates.normalized(template)).length;
    }

    /**
     * The first two rows are details of June, 50 cells each with 5 conditions on the quantity, so that every condition is met
     * somewhere; the others are texts.
     */
    private ObjectNode largeTemplate(int cells, boolean full) {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        ObjectNode template = template((cells + 49) / 50, 50, sales);
        ((ObjectNode) template.at("/sources/0")).putArray("filters").add(Templates.json("{'fieldId':"
                + sales.field("order_date") + ",'operator':'BETWEEN','values':['2026-06-01','2026-06-30']}"));
        for (int i = 0; i < cells; i++) {
            ObjectNode style = Templates.json("{'color':'" + rgb(i) + "','backgroundColor':'" + rgb(100_000 + i) + "'}");
            if (full) {
                style.put("bold", true);
                for (String side : List.of("top", "right", "bottom", "left")) {
                    style.withObject("/borders").putObject(side).put("style", "THIN").put("color", rgb(200_000 + i));
                }
            }
            int row = i / 50 + 1;
            int column = i % 50 + 1;
            if (row > 2) {
                addCell(template, row, column, "TEXT", null, "'text':'x'", null, style.toString());
                continue;
            }
            ObjectNode[] conditions = new ObjectNode[5];
            for (int c = 0; c < 5; c++) {
                conditions[c] = when(c == 4 ? "GT" : "LTE", String.valueOf(c == 4 ? 4 : c + 1),
                        "'color':'" + rgb(300_000 + 5 * i + c) + "','bold':true");
            }
            addCell(template, row, column, column == 1 ? "DETAIL" : "VALUE", sales.field("quantity"),
                    column > 1 ? null : "'sorts':[{'fieldId':" + sales.field("order_id") + ",'direction':'ASC'}]",
                    column > 1 ? null : "DOWN", style.toString(), conditions);
        }
        return template;
    }

    private static String rgb(int value) {
        return "#%06X".formatted(value);
    }

    private JsonNode saveRenderAndExport(String what, ObjectNode template) throws Exception {
        long start = System.nanoTime();
        long report = createPublished(template);
        long saved = System.nanoTime();
        JsonNode rendered = json(admin.send(render(report)), 200);
        long shown = System.nanoTime();
        HttpResponse<byte[]> file = admin.send(exportRequest(report), HttpResponse.BodyHandlers.ofByteArray());
        long exported = System.nanoTime();
        assertThat(file.statusCode()).isEqualTo(200);
        System.out.printf("ReportConditionIT: %s: %,d bytes, %,d result cells, %,d styles; save %d ms, render %d ms, export %d ms%n",
                what, bytes(template), rendered.get("cells").size(), rendered.get("styles").size(),
                (saved - start) / 1_000_000, (shown - saved) / 1_000_000, (exported - shown) / 1_000_000);
        XSSFSheet sheet = sheet(file);
        assertSameColors(sheet, rendered);
        boolean borders = !rendered.at("/page/gridLines").asBoolean();
        assertThat(sheet.getRow(0).getCell(0).getCellStyle().getBorderTop())
                .isEqualTo(borders ? BorderStyle.THIN : BorderStyle.NONE);
        return rendered;
    }

    // ---- templates -----------------------------------------------------------------------------------

    private static ObjectNode template(int rows, int columns, SalesDataset dataset) {
        return Templates.json("{'templateVersion':1,'rowCount':" + rows + ",'columnCount':" + columns
                + ",'sources':[{'id':'s1','name':'来源','datasetId':" + dataset.datasetId() + "}],'cells':[]}");
    }

    /** @param values the list, without brackets; empty for none */
    private static ObjectNode when(String operator, String values, String style) {
        return Templates.json("{'operator':'" + operator + "'" + (values.isEmpty() ? "" : ",'values':[" + values + "]")
                + ",'style':{" + style + "}}");
    }

    private static void addCell(ObjectNode template, int row, int column, String type, Long field, String content,
            String expand, String style, ObjectNode... conditions) {
        ObjectNode cell = ((ArrayNode) template.get("cells")).addObject()
                .put("id", "c" + row + "-" + column).put("row", row).put("column", column);
        if (expand != null) {
            cell.put("expand", expand);
        }
        if (style != null) {
            cell.set("style", Templates.json(style));
        }
        if (conditions.length > 0) {
            cell.putArray("conditions").addAll(List.of(conditions));
        }
        cell.set("content", Templates.json("{'type':'" + type + "'"
                + (field == null ? "" : ",'sourceId':'s1','fieldId':" + field) + (content == null ? "" : "," + content) + "}"));
    }

    // ---- requests ------------------------------------------------------------------------------------

    private long createPublished(Object template) throws Exception {
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        publish(report);
        return report;
    }

    private HttpRequest.Builder preview(Object template) {
        return request("/api/reports/preview").timeout(TIMEOUT)
                .POST(body(Map.of("template", template, "parameters", Map.of())));
    }

    private HttpRequest.Builder render(long report) {
        return request("/api/reports/" + report + "/render").timeout(TIMEOUT).POST(body(Map.of()));
    }

    private HttpRequest.Builder exportRequest(long report) {
        return request("/api/reports/" + report + "/export").timeout(TIMEOUT).header("Accept", XLSX).POST(body(Map.of()));
    }

    private XSSFSheet export(ApiClient client, long report) throws Exception {
        HttpResponse<byte[]> response = client.send(exportRequest(report), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        return sheet(response);
    }

    private static XSSFSheet sheet(HttpResponse<byte[]> response) throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            return workbook.getSheetAt(0);
        }
    }
}
