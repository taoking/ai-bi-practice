package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.report.render.ReportSlots;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /api/reports/preview/sql} and {@code POST /api/reports/{id}/sql} (PRD US-94, US-96, US-97, 架构 §2.6.8). Most
 * datasources here cannot be connected to and have a password that cannot be decrypted: neither is needed.
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportSqlIT extends SalesReportHttp {

    private static final int MAX_TEXT = 1_000_000;
    private static final String SQL_DATASET_MESSAGE = "SQL 数据集的查询语句只有管理员能查看";
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{16}");

    @Autowired
    ReportSlots slots;

    // ---- who may see it ----------------------------------------------------------------------------

    /** What a refusal must not tell: everything in the SQL of {@link #template(Dataset)}, and the names around it. */
    private Set<String> secretsOf(JsonNode shown, Dataset... datasets) {
        Set<String> secrets = new HashSet<>(Set.of("SELECT", "FROM", "sample", "orders", "city", "amount", "day",
                "secret-value", "secret-source", "secret-text", "c-a1", "sqlSha256", "POSTGRESQL"));
        for (JsonNode source : shown.get("sources")) {
            for (JsonNode statement : source.get("statements")) {
                assertThat(statement.get("sql").asString()).contains("sample", "orders", "city", "amount", "day");
                assertThat(statement.at("/params/0/value").asString()).isEqualTo("secret-value");
                secrets.add(statement.get("sqlSha256").asString());
            }
        }
        for (Dataset dataset : datasets) {
            secrets.add(jdbc.sql("SELECT name FROM dataset WHERE id = ?").param(dataset.id()).query(String.class).single());
        }
        assertThat(secrets).anyMatch(FINGERPRINT.asMatchPredicate());
        return secrets;
    }

    private JsonNode assertNothingShown(ApiClient client, HttpRequest.Builder request, String code, Set<String> secrets)
            throws Exception {
        JsonNode body = assertRefused(client, request, 403, code);
        assertThat(body.has("details")).isFalse();
        assertThat(body.has("sources")).isFalse();
        assertThat(body.toString()).doesNotContain(secrets);
        return body;
    }

    /**
     * Publishing a report opens its result, not its SQL; and a grant is no right to the report of somebody else. Who is
     * not the owner is told the same with and without the grant, so nobody learns from it whether they have one.
     */
    @ParameterizedTest
    @EnumSource(ReportVisibility.class)
    void onlyTheOwnerWithTheGrantsAndAdministratorsSeeTheSqlOfASavedReport(ReportVisibility visibility,
            CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long ownerId = insertUser(Role.EDITOR);
        long otherId = insertUser(Role.EDITOR);
        long ungrantedId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        List.of(ownerId, otherId, viewerId).forEach(user -> insertGrant(datasource, user));
        long report = createReport(dataset, ownerId);
        long ownReportOfTheViewer = createReport(dataset, viewerId);
        setVisibility(report, visibility);
        setVisibility(ownReportOfTheViewer, visibility);
        ApiClient owner = loginAs(ownerId);
        List<ApiClient> others = List.of(loginAs(otherId), loginAs(ungrantedId));
        ApiClient viewer = loginAs(viewerId);

        JsonNode shown = json(admin.send(sql(report)), 200);
        assertThat(json(owner.send(sql(report)), 200)).isEqualTo(shown);
        Set<String> secrets = secretsOf(shown, dataset);
        int lines = viewedLines(output).size();

        boolean everybody = visibility == ReportVisibility.ALL_USERS;
        for (ApiClient other : others) {
            assertNothingShown(other, sql(report), everybody ? "FORBIDDEN" : "RESOURCE_NOT_VISIBLE", secrets);
        }
        assertNothingShown(viewer, sql(report), "FORBIDDEN", secrets);
        assertNothingShown(viewer, sql(ownReportOfTheViewer), "FORBIDDEN", secrets);

        insertVisibleUsers(report, otherId, ungrantedId, viewerId);
        for (ApiClient other : others) {
            assertNothingShown(other, sql(report),
                    visibility == ReportVisibility.UNPUBLISHED ? "RESOURCE_NOT_VISIBLE" : "FORBIDDEN", secrets);
        }
        assertNothingShown(viewer, sql(report), "FORBIDDEN", secrets);

        revokeGrants(ownerId);
        assertNothingShown(owner, sql(report), "DATASOURCE_NOT_GRANTED", secrets);
        // Not even that a parameter is wrong or the template is not valid any more.
        assertNothingShown(owner, sql(report, Map.of("p-none", 1)), "DATASOURCE_NOT_GRANTED", secrets);

        jdbc.sql("UPDATE app_user SET role = 'VIEWER' WHERE id = ?").param(ownerId).update();
        insertGrant(datasource, ownerId);
        assertNothingShown(loginAs(ownerId), sql(report), "FORBIDDEN", secrets);
        assertThat(viewedLines(output)).hasSize(lines);
    }

    @Test
    void aTemplateNeedsAnEditorWithTheGrants(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long editorId = insertUser(Role.EDITOR);
        long viewerId = insertUser(Role.VIEWER);
        insertGrant(datasource, viewerId);
        ApiClient editor = loginAs(editorId);
        Set<String> secrets = secretsOf(json(admin.send(previewSql(template(dataset))), 200), dataset);

        assertNothingShown(loginAs(viewerId), previewSql(template(dataset)), "FORBIDDEN", secrets);
        assertNothingShown(editor, previewSql(template(dataset)), "DATASOURCE_NOT_GRANTED", secrets);
        Dataset unknownField = new Dataset(dataset.id(), MISSING, dataset.amount(), dataset.day());
        assertNothingShown(editor, previewSql(template(unknownField)), "DATASOURCE_NOT_GRANTED", secrets);
        assertThat(viewedLines(output)).hasSize(1);

        insertGrant(datasource, editorId);
        json(editor.send(previewSql(template(dataset))), 200);
        assertError(editor.send(previewSql(template(unknownField))), 422, "REPORT_INVALID");
    }

    /** The dataset of the cells may be used in each case, the other one only offers values or no cell uses it. */
    @ParameterizedTest
    @EnumSource(ReportVisibility.class)
    void everyDatasetOfTheTemplateNeedsAGrant(ReportVisibility visibility) throws Exception {
        long granted = insertDatasource("GRANTED");
        long restricted = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(granted);
        Dataset other = insertDataset(restricted);
        long editorId = insertUser(Role.EDITOR);
        insertGrant(granted, editorId);
        ApiClient editor = loginAs(editorId);

        Map<String, Object> asOptions = withOptionsFrom(template(dataset), other);
        List<Object> sources = new ArrayList<>((List<?>) template(dataset).get("sources"));
        sources.add(source("s2", "unused", other.id()));
        Map<String, Object> asUnusedSource = with(template(dataset), "sources", sources);
        for (Map<String, Object> template : List.of(asOptions, asUnusedSource)) {
            long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
            jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(editorId, report).update();
            setVisibility(report, visibility);
            Set<String> secrets = secretsOf(json(admin.send(sql(report)), 200), dataset, other);

            assertNothingShown(editor, sql(report), "DATASOURCE_NOT_GRANTED", secrets);
            assertNothingShown(editor, previewSql(template), "DATASOURCE_NOT_GRANTED", secrets);

            insertGrant(restricted, editorId);
            json(editor.send(sql(report)), 200);
            json(editor.send(previewSql(template)), 200);
            jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = ?").param(restricted).update();
        }
    }

    /** All or nothing, and an editor does not learn either that the stored SQL is not valid. */
    @Test
    void oneSqlDatasetHidesEverythingFromEditors(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("ALL_EDITORS");
        Dataset dataset = insertDataset(datasource);
        long valid = insertSqlDataset(datasource, "SELECT region_code FROM \"sample\".\"regions\"");
        long broken = insertSqlDataset(insertDatasource("ALL_EDITORS"), "SELECT FROM hidden_table WHERE (");
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);
        Set<String> secrets = secretsOf(json(admin.send(previewSql(template(dataset))), 200), dataset);
        secrets.addAll(Set.of("regions", "region_code", "hidden_table"));

        for (long sqlDataset : new long[] {valid, broken}) {
            List<Object> sources = new ArrayList<>((List<?>) template(dataset).get("sources"));
            sources.add(source("s2", "unused", sqlDataset));
            Map<String, Object> template = with(template(dataset), "sources", sources);
            long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
            jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(editorId, report).update();

            for (HttpRequest.Builder request : List.of(sql(report), previewSql(template))) {
                assertThat(assertNothingShown(editor, request, "FORBIDDEN", secrets).get("message").asString())
                        .isEqualTo(SQL_DATASET_MESSAGE);
            }
            // Told before it: what is wrong with the parameters.
            assertError(editor.send(sql(report, Map.of("p-none", 1))), 400, "VALIDATION_FAILED");
            assertError(editor.send(previewSql(template, Map.of("p-none", 1))), 400, "VALIDATION_FAILED");
        }
        assertThat(viewedLines(output)).hasSize(1);

        // Used by a cell, an ADMIN sees it or what is wrong with it.
        json(admin.send(previewSql(aggregates(valid, fieldOf(valid), 1, List.of()))), 200);
        assertError(admin.send(previewSql(aggregates(broken, fieldOf(broken), 1, List.of()))), 422, "SQL_PARSE_ERROR");

        // Values to choose from are not in the SQL of the report.
        Map<String, Object> asOptions = with(template(dataset), "parameters", List.of(Map.of("id", "p1", "name", "区域",
                "type", "SINGLE_SELECT", "optionSource", Map.of("datasetId", broken, "fieldId", fieldOf(broken)))));
        json(editor.send(previewSql(asOptions)), 200);
    }

    @Test
    void otherRefusals() throws Exception {
        Dataset dataset = openDataset();
        long report = createReport(dataset, adminId);
        ApiClient anonymous = new ApiClient(port).withCsrf();
        for (HttpRequest.Builder request : List.of(sql(report), previewSql(template(dataset)))) {
            assertRefused(anonymous, request, 401, "UNAUTHENTICATED");
            assertRefused(new ApiClient(port), request, 403, "CSRF_INVALID");
        }
        assertThat(assertRefused(admin, sql(MISSING), 404, "NOT_FOUND").at("/details/resourceType").asString())
                .isEqualTo("REPORT");
        assertRefused(admin, request("/api/reports/" + report + "/sql").POST(HttpRequest.BodyPublishers.ofString("[]")),
                400, "BAD_REQUEST");
        assertRefused(admin, request("/api/reports/preview/sql").POST(body(Map.of())), 400, "VALIDATION_FAILED");

        // Complete, as only those see it who may change the template.
        jdbc.sql("UPDATE report SET template = jsonb_set(template, '{cells,0,content,fieldId}', '999999999') WHERE id = ?")
                .param(report).update();
        JsonNode invalid = assertRefused(admin, sql(report), 422, "REPORT_INVALID");
        assertThat(invalid.at("/details/problems/0/reason").asString()).isEqualTo("FIELD_NOT_FOUND");
    }

    // ---- what is shown -----------------------------------------------------------------------------

    /** Two datasources, the one with the higher ID first in the template; neither slots nor an audit row nor a connection. */
    @Test
    void everySourceWithItsStatementsAndNothingRuns(CapturedOutput output) throws Exception {
        long low = insertDatasource("GRANTED");
        long high = insertDatasource("GRANTED");
        Dataset far = insertDataset(high);
        Dataset orders = insertDataset(low);
        Dataset linked = insertDataset(low);
        Map<String, Object> template = new LinkedHashMap<>(Map.of("templateVersion", 1, "rowCount", 2, "columnCount", 3,
                "parameters", List.of(Map.of("id", "p1", "name", "城市", "type", "MULTI_SELECT", "valueType", "STRING",
                        "defaultValue", Map.of("mode", "FIXED", "value", List.of("上海", "北京"))))));
        template.put("sources", List.of(source("far", "外部", far.id()), source("unused", "备用", linked.id()),
                with(source("orders", "本月", orders.id()), "filters", List.of(
                        Map.of("fieldId", orders.city(), "operator", "IN", "parameterId", "p1"),
                        Map.of("fieldId", orders.amount(), "operator", "GTE", "values", List.of(0.5)))),
                with(source("linked", "上月", linked.id()), "links",
                        List.of(Map.of("fieldId", linked.city(), "cellId", "a1")))));
        template.put("cells", List.of(
                Map.of("id", "a1", "row", 1, "column", 1, "expand", "DOWN", "content",
                        Map.of("type", "GROUP", "sourceId", "orders", "fieldId", orders.city(), "direction", "ASC")),
                aggregate("c1", 1, 3, "linked", linked.amount(), "SUM"),
                aggregate("b1", 1, 2, "orders", orders.amount(), "SUM"),
                aggregate("b2", 2, 2, "orders", orders.amount(), "SUM"),
                aggregate("a2", 2, 1, "orders", orders.amount(), "MAX"),
                aggregate("c2", 2, 3, "far", far.amount(), "SUM")));
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        State before = state();

        JsonNode previewed;
        JsonNode stored;
        try (var first = slots.acquire(List.of(low, high)); var second = slots.acquire(List.of(low, high))) {
            assertError(admin.send(request("/api/reports/" + report + "/render").POST(body(Map.of()))), 503, "QUERY_BUSY");
            previewed = json(admin.send(previewSql(template)), 200);
            stored = json(admin.send(sql(report)), 200);
        }

        assertThat(state()).isEqualTo(before);
        assertThat(stored).isEqualTo(previewed);
        assertThat(stored.propertyNames()).containsExactlyInAnyOrder("limit", "sources", "alignments");
        assertThat(stored.get("limit").asInt()).isEqualTo(10_000);
        assertThat(stored.get("sources").valueStream().map(source -> {
            assertThat(source.propertyNames()).containsExactlyInAnyOrder("sourceId", "name", "datasourceId",
                    "datasourceType", "timezone", "statements");
            assertThat(source.get("datasourceType").asString()).isEqualTo("POSTGRESQL");
            assertThat(source.get("timezone").asString()).isEqualTo("UTC");
            return "%s %s %d %d".formatted(source.get("sourceId").asString(), source.get("name").asString(),
                    source.get("datasourceId").asLong(), source.get("statements").size());
        })).containsExactly("unused 备用 " + low + " 0", "orders 本月 " + low + " 2", "linked 上月 " + low + " 1",
                "far 外部 " + high + " 1");
        assertThat(JSON.readTree("""
                [{"groupCell":{"cellId":"a1","row":1,"column":1},"sourceIds":["orders","linked"]}]"""))
                .isEqualTo(stored.get("alignments"));

        JsonNode total = stored.at("/sources/1/statements/0");
        assertThat(total.propertyNames()).containsExactlyInAnyOrder("kind", "groupCells", "cells", "sql", "params",
                "sqlSha256");
        assertThat(total.get("kind").asString()).isEqualTo("AGGREGATES");
        assertThat(total.get("groupCells")).isEmpty();
        assertThat(total.get("cells")).isEqualTo(JSON.readTree("""
                [{"cellId":"a2","row":2,"column":1},{"cellId":"b2","row":2,"column":2}]"""));
        assertThat(total.get("params")).isEqualTo(JSON.readTree("""
                [{"index":1,"type":"STRING","value":"上海"},{"index":2,"type":"STRING","value":"北京"},
                 {"index":3,"type":"DECIMAL","value":"0.5"}]"""));
        assertThat(total.get("sql").asString()).startsWith("SELECT").doesNotContain("上海");
        assertThat(total.get("sqlSha256").asString()).matches(FINGERPRINT);
        JsonNode byCity = stored.at("/sources/1/statements/1");
        assertThat(byCity.get("groupCells")).isEqualTo(JSON.readTree("[{\"cellId\":\"a1\",\"row\":1,\"column\":1}]"));
        assertThat(byCity.get("cells")).isEqualTo(JSON.readTree("[{\"cellId\":\"b1\",\"row\":1,\"column\":2}]"));

        assertThat(viewedLines(output)).hasSize(6).allMatch(line -> line.contains("entry=REPORT_PREVIEW"));
        assertThat(viewedLines(output).subList(0, 3)).allMatch(line -> line.contains("reportId=-"));
        assertThat(viewedLines(output).subList(3, 6)).allMatch(line -> line.contains("reportId=" + report));
        assertThat(output.getAll()).doesNotContain("query.executed", "query.failed", "上海");

        // An empty value is not the default.
        JsonNode all = json(admin.send(sql(report, Map.of("p1", List.of()))), 200);
        assertThat(all.at("/sources/1/statements/0/params")).hasSize(1);
    }

    @Test
    void aReportWithoutQueriesHasNoSources() throws Exception {
        Map<String, Object> template = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1, "sources", List.of(),
                "cells", List.of(Map.of("id", "c1", "row", 1, "column", 1, "content", Map.of("type", "TEXT", "text", "x"))));

        assertThat(json(admin.send(previewSql(template)), 200))
                .isEqualTo(JSON.readTree("{\"limit\":10000,\"sources\":[],\"alignments\":[]}"));
    }

    /** With the defaults and with other values, saved or not. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void theFingerprintsAreThoseOfTheQueriesThatRun(DatabaseKind kind, CapturedOutput output) throws Exception {
        for (String file : List.of("t1-with-parameter.json", "parameter-date-offset.json")) {
            JsonNode template = remapSample(withoutOptions(file), sales(kind));
            long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
            int from = output.getAll().length();
            json(admin.send(request("/api/reports/" + report + "/render").timeout(Duration.ofSeconds(60))
                    .POST(body(Map.of()))), 200);
            List<String> executed = fingerprints(output.getAll().substring(from));
            assertThat(executed).isNotEmpty();

            for (JsonNode shown : List.of(json(admin.send(sql(report)), 200), json(admin.send(previewSql(template)), 200))) {
                assertThat(statements(shown).stream().map(statement -> statement.get("sqlSha256").asString()))
                        .containsExactlyElementsOf(executed);
            }
        }
    }

    // ---- how much is shown -------------------------------------------------------------------------

    /** One parameter with 1000 values in 19 filters: some 60,000 characters in the request, a million in the answer. */
    @Test
    void theTextMayBeAsLongAsTheLimitAndNoLonger(CapturedOutput output) throws Exception {
        Dataset dataset = openDataset();
        IntFunction<List<String>> values = length -> IntStream.range(0, 1000).mapToObj("%04d"::formatted)
                .map(value -> value + "字".repeat(length / 1000 + (Integer.parseInt(value) < length % 1000 ? 1 : 0))).toList();
        List<Object> filters = new ArrayList<>();
        IntStream.range(0, 19).forEach(i -> filters.add(
                Map.of("fieldId", dataset.city(), "operator", "IN", "parameterId", "p1")));
        filters.add(Map.of("fieldId", dataset.city(), "operator", "EQ", "parameterId", "p2"));
        Map<String, Object> template = with(aggregates(dataset.id(), dataset.city(), 1, filters), "parameters",
                List.of(Map.of("id", "p1", "name", "城市", "type", "MULTI_SELECT", "valueType", "STRING"),
                        Map.of("id", "p2", "name", "一个", "type", "SINGLE_SELECT", "valueType", "STRING")));
        long shortest = textLength(json(admin.send(previewSql(template,
                Map.of("p1", values.apply(0), "p2", "x"))), 200));
        int missing = (int) (MAX_TEXT - shortest);
        assertThat(missing).isGreaterThan(0);

        List<String> longest = values.apply(missing / 19);
        String rest = "x".repeat(1 + missing % 19);
        JsonNode exact = json(admin.send(previewSql(template, Map.of("p1", longest, "p2", rest))), 200);
        assertThat(textLength(exact)).isEqualTo(MAX_TEXT);
        int lines = viewedLines(output).size();

        assertTooLong(previewSql(template, Map.of("p1", longest, "p2", rest + "x")));
        assertThat(viewedLines(output)).hasSize(lines);
    }

    /**
     * 30 statements × 20 filters × 1000 values. Only 10 characters each: with the longest values allowed, code without the
     * limit would answer with half a gigabyte, and this test would hang instead of failing.
     */
    @Test
    void aSmallRequestCannotAskForAnEnormousAnswer(CapturedOutput output) throws Exception {
        Dataset dataset = openDataset();
        List<Object> filters = new ArrayList<>();
        IntStream.range(0, 20).forEach(i -> filters.add(
                Map.of("fieldId", dataset.city(), "operator", "IN", "parameterId", "p1")));
        Map<String, Object> template = with(uniqueValues(dataset.id(), dataset.city(), filters), "parameters",
                List.of(Map.of("id", "p1", "name", "城市", "type", "MULTI_SELECT", "valueType", "STRING")));
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        Map<String, Object> parameters = Map.of("p1", IntStream.range(0, 1000)
                .mapToObj(i -> "%04d".formatted(i) + "x".repeat(6)).toList());

        assertTooLong(sql(report, parameters));
        assertThat(viewedLines(output)).isEmpty();
    }

    @Test
    void thirtyStatementsOfTheLongestSqlDatasetFit() throws Exception {
        String start = "SELECT region_code, '";
        String end = "' AS pad FROM \"sample\".\"regions\"";
        long dataset = insertSqlDataset(insertDatasource("GRANTED"),
                start + "x".repeat(20_000 - start.length() - end.length()) + end);

        JsonNode shown = json(admin.send(previewSql(uniqueValues(dataset, fieldOf(dataset), List.of()))), 200);

        assertThat(statements(shown)).hasSize(30)
                .allSatisfy(statement -> assertThat(statement.get("sql").asString()).hasSizeGreaterThan(20_000));
        assertThat(textLength(shown)).isBetween(600_000L, (long) MAX_TEXT);
    }

    private void assertTooLong(HttpRequest.Builder request) throws Exception {
        State before = state();
        HttpResponse<String> response = admin.send(request);
        // Without the body in the message, unlike assertRefused: if this fails, it is the whole text.
        assertThat(response.statusCode()).isEqualTo(422);
        JsonNode refused = assertError(response, 422, "REPORT_TOO_LARGE");
        assertThat(state()).isEqualTo(before);
        assertThat(refused.get("message").asString())
                .isEqualTo("SQL 和参数值太长，合计最多 1,000,000 个字符，不能显示。请减少多选参数选中的值，或减少筛选条件");
        assertThat(refused.get("details")).isEqualTo(JSON.readTree("{\"limit\":\"SQL_TEXT_LENGTH\",\"max\":1000000}"));
        assertThat(refused.has("sources")).isFalse();
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private HttpRequest.Builder sql(long report) {
        return request("/api/reports/" + report + "/sql").POST(body(Map.of()));
    }

    private HttpRequest.Builder sql(long report, Map<String, Object> parameters) {
        return request("/api/reports/" + report + "/sql").POST(body(Map.of("parameters", parameters)));
    }

    private HttpRequest.Builder previewSql(Object template) {
        return request("/api/reports/preview/sql").POST(body(Map.of("template", template)));
    }

    private HttpRequest.Builder previewSql(Object template, Map<String, Object> parameters) {
        return request("/api/reports/preview/sql").POST(body(Map.of("template", template, "parameters", parameters)));
    }

    private static Map<String, Object> source(String id, String name, long dataset) {
        return Map.of("id", id, "name", name, "datasetId", dataset);
    }

    private static Map<String, Object> aggregate(String id, int row, int column, String source, long field,
            String aggregation) {
        return Map.of("id", id, "row", row, "column", column, "content", Map.of("type", "AGGREGATE", "sourceId", source,
                "fieldId", field, "aggregation", aggregation));
    }

    private static Map<String, Object> aggregates(long dataset, long field, int count, List<?> filters) {
        return template(dataset, IntStream.rangeClosed(1, count)
                .mapToObj(column -> aggregate("c" + column, 1, column, "s1", field, "COUNT")).toList(), filters);
    }

    /** 30 cells, each with a statement of its own. */
    private static Map<String, Object> uniqueValues(long dataset, long field, List<?> filters) {
        return with(template(dataset, IntStream.rangeClosed(1, 30).mapToObj(column -> Map.of("id", "c" + column, "row", 1,
                "column", column, "content", Map.of("type", "VALUE", "sourceId", "s1", "fieldId", field))).toList(),
                filters), "columnCount", 30);
    }

    private static Map<String, Object> withOptionsFrom(Map<String, Object> template, Dataset dataset) {
        return with(template, "parameters", List.of(Map.of("id", "p1", "name", "城市", "type", "SINGLE_SELECT",
                "optionSource", Map.of("datasetId", dataset.id(), "fieldId", dataset.city()))));
    }

    /** {@link #remapSample} does not know the datasets of parameters. */
    private static ObjectNode withoutOptions(String file) {
        var template = (ObjectNode) JSON.readTree(sample(file).template().toString());
        template.path("parameters").forEach(parameter ->
                ((ObjectNode) parameter).remove("optionSource"));
        return template;
    }

    /** With the field {@code region_code}. */
    private long insertSqlDataset(long datasource, String sql) {
        long id = jdbc.sql("""
                INSERT INTO dataset (name, kind, datasource_id, sql_text, owner_id, created_at, updated_at)
                VALUES (?, 'SQL', ?, ?, ?, now(), now()) RETURNING id""")
                .params(uniqueName(), datasource, sql, adminId).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware,
                                           display_name, role, hidden)
                VALUES (?, 'region_code', 1, 'x', 'STRING', false, '区域', 'DIMENSION', false)""").param(id).update();
        return id;
    }

    private long fieldOf(long dataset) {
        return jdbc.sql("SELECT id FROM dataset_field WHERE dataset_id = ?").param(dataset).query(Long.class).single();
    }

    private static List<JsonNode> statements(JsonNode shown) {
        return shown.get("sources").valueStream().flatMap(source -> source.get("statements").valueStream()).toList();
    }

    private static long textLength(JsonNode shown) {
        return statements(shown).stream().mapToLong(statement -> statement.get("sql").asString().length()
                + statement.get("params").valueStream().mapToLong(param -> param.get("value").asString().length()).sum())
                .sum();
    }

    private static List<String> viewedLines(CapturedOutput output) {
        return output.getAll().lines().filter(line -> line.contains("query.sql_viewed")).toList();
    }

    /** Of {@code query.executed}, in the order of the statements. */
    private static List<String> fingerprints(String log) {
        Pattern fields = Pattern.compile(" sqlSha256=(\\w+)|extraSqlSha256=([\\w,]+)");
        return log.lines().filter(line -> line.contains("query.executed")).flatMap(line -> fields.matcher(line).results())
                .map(match -> match.group(1) == null ? match.group(2) : match.group(1))
                .flatMap(value -> List.of(value.split(",")).stream()).filter(FINGERPRINT.asMatchPredicate()).toList();
    }
}
