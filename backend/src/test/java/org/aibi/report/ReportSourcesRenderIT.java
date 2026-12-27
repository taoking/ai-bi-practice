package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.security.Role;
import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Feature;
import org.aibi.report.template.Templates.Sample;
import org.aibi.support.ApiClient;
import org.aibi.support.SampleMysql;
import org.aibi.support.SamplePg;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reports of several sources over HTTP on PostgreSQL, MySQL and MariaDB (CR-008 §5.4, 架构 §2.15.10): the numbers, the data
 * without a row, and who is told what about it.
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportSourcesRenderIT extends SalesReportHttp {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String TOTALS = "合计格包含它们，按行相加的公式不包含。";
    /** By {@link #table}, over all tests. */
    private static final List<Map.Entry<DatabaseKind, String>> TABLES = new ArrayList<>();

    @AfterAll
    static void dropTables() throws SQLException {
        for (Map.Entry<DatabaseKind, String> table : TABLES) {
            execute(table.getKey(), "DROP TABLE IF EXISTS sample." + table.getValue());
        }
        TABLES.clear();
    }

    // ---- the samples ---------------------------------------------------------------------------------

    /** T3 without E3, F3 and E4, which are formulas (#591); every region against queries of its own. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void t3NumbersMatchOnAllThreeDatabases(DatabaseKind kind) throws Exception {
        Sample sample = sample("t3-multi-source.json");
        ObjectNode template = (ObjectNode) remapSample(sample.template(), Map.of(1L, sales(kind), 2L, regions(kind)));
        removeFormulas(template);

        JsonNode result = json(admin.send(preview(template)), 200);

        assertMatches(sample, result);
        List<List<Object>> expected = new ArrayList<>();
        try (Connection connection = superuser(kind); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT r.region_name, r.manager,
                               (SELECT SUM(amount) FROM sample.sales_orders WHERE region = r.region_name
                                   AND order_date BETWEEN '2026-06-01' AND '2026-06-30'),
                               (SELECT SUM(amount) FROM sample.sales_orders WHERE region = r.region_name
                                   AND order_date BETWEEN '2026-05-01' AND '2026-05-31'),
                               (SELECT COUNT(DISTINCT customer_name) FROM sample.sales_orders WHERE region = r.region_name
                                   AND order_date BETWEEN '2026-06-01' AND '2026-06-30')
                          FROM sample.regions r""")) {
            while (rows.next()) {
                expected.add(Arrays.asList(rows.getString(1), rows.getString(2), text(rows.getBigDecimal(3)),
                        text(rows.getBigDecimal(4)), rows.getString(5)));
            }
        }
        Map<String, String> cells = cells(result);
        assertThat(IntStream.rangeClosed(3, 7).mapToObj(row -> Stream.of("A", "B", "C", "D", "G")
                .map(column -> (Object) cells.get(column + row)).toList())).hasSize(5)
                .containsExactlyInAnyOrderElementsOf(expected);
    }

    static Stream<Arguments> samplesOnlyWithLinks() {
        return Templates.samples("valid").stream().filter(sample -> sample.requires().equals(Set.of(Feature.LINKS)))
                .flatMap(sample -> Stream.of(DatabaseKind.values()).map(kind -> Arguments.of(sample, kind)));
    }

    /** Dataset 3 is on another database than the orders, so that all pairs in a circle are matched by value. */
    @ParameterizedTest
    @MethodSource("samplesOnlyWithLinks")
    void samplesWithLinksShowWhatTheyExpect(Sample sample, DatabaseKind kind) throws Exception {
        DatabaseKind other = DatabaseKind.values()[(kind.ordinal() + 1) % DatabaseKind.values().length];
        JsonNode template = remapSample(sample.template(),
                Map.of(1L, sales(kind), 2L, regions(kind), 3L, regions(other)));

        JsonNode previewed = json(admin.send(preview(template)), 200);

        assertMatches(sample, previewed);
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        assertThat(json(admin.send(get(report)), 200)).isNotNull();
        assertSameResult(json(admin.send(render(report)), 200), previewed);
        assertThat(footer(admin, report)).isEqualTo(messages(previewed));
    }

    @Test
    void thereAreSamplesWithLinks() {
        assertThat(samplesOnlyWithLinks()).hasSizeGreaterThanOrEqualTo(4 * 3);
    }

    /** CR-008 §5.4: city × product instead of city × category leaves out 12 groups of 10,646.80. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void byProductTwelveGroupsHaveNoRow(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        ObjectNode template = (ObjectNode) remapSample(sample("links-two-levels-unmatched.json").template(), sales);
        long product = sales.field("product_name");
        ((ObjectNode) template.at("/sources/1/links/1")).put("fieldId", product);
        template.get("cells").valueStream().filter(cell -> cell.get("id").asString().equals("c-b2"))
                .forEach(cell -> ((ObjectNode) cell.get("content")).put("fieldId", product));

        JsonNode result = json(admin.send(preview(template)), 200);

        Map<String, String> cells = cells(result);
        int last = result.get("rowCount").asInt();
        BigDecimal rows = IntStream.range(2, last).mapToObj(row -> cells.get("D" + row)).filter(value -> value != null)
                .map(BigDecimal::new).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(new BigDecimal(cells.get("D" + last)).subtract(rows)).isEqualByComparingTo("10646.80");
        assertThat(messages(result)).singleElement().asString().startsWith("来源“上月”有 12 组“城市、商品”在表里没有对应的行：")
                .endsWith(" 等。" + TOTALS);
    }

    // ---- spellings -----------------------------------------------------------------------------------

    /**
     * CR-008 §5.4: one region written in four ways. Where the database takes them for the same there is one row with all of
     * it; PostgreSQL does not, and says what has no row.
     */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void spellingsThatTheDatabaseTakesForTheSameAreOneRow(DatabaseKind kind) throws Exception {
        long datasource = insertDatasource(kind);
        SalesDataset regions = table(kind, datasource, VARCHAR, "('EaSt', NULL, 0)");
        SalesDataset may = table(kind, datasource, VARCHAR, "('East', NULL, 60)", "('East', NULL, 40)");
        SalesDataset june = table(kind, datasource, VARCHAR, "('east', NULL, 100)", "('EAST', NULL, 50)");

        JsonNode result = json(admin.send(preview(byKey(regions, june, may))), 200);

        if (kind == DatabaseKind.POSTGRESQL) {
            assertThat(rows(result)).containsExactly(Arrays.asList("EaSt", null, null));
            // Within a datasource nothing is said about case.
            assertThat(messages(result)).hasSize(2).allMatch(message -> message.endsWith(TOTALS));
            assertThat(messages(result).get(0)).startsWith("来源“B”有 2 组“键”在表里没有对应的行：").contains("east", "EAST");
            assertThat(messages(result).get(1)).startsWith("来源“C”有 1 组“键”在表里没有对应的行：East。");
        } else {
            assertThat(rows(result)).containsExactly(List.of("EaSt", "150", "100"));
            assertThat(messages(result)).isEmpty();
        }
    }

    /** Between datasources only the same text is the same; the notice tells that it may be about case alone. */
    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, mode = Mode.EXCLUDE, names = "POSTGRESQL")
    void betweenDatasourcesTheTextHasToBeTheSame(DatabaseKind kind) throws Exception {
        SalesDataset regions = table(DatabaseKind.POSTGRESQL, insertDatasource(DatabaseKind.POSTGRESQL), VARCHAR,
                "('East', NULL, 0)", "('North', NULL, 0)", "(NULL, NULL, 0)");
        SalesDataset orders = table(kind, insertDatasource(kind), VARCHAR, "('EAST', NULL, 5)", "('North', NULL, 7)",
                "(NULL, NULL, 9)");

        JsonNode result = json(admin.send(preview(byKey(regions, orders))), 200);

        assertThat(rows(result)).containsExactly(Arrays.asList("East", null), List.of("North", "7"),
                Arrays.asList(null, "9"));
        assertThat(messages(result)).containsExactly("来源“B”有 1 组“键”在表里没有对应的行：EAST。" + TOTALS
                + "有几组只差大小写或首尾空格。");
    }

    /**
     * The regions have {@code East} and {@code east}, the database of the orders makes one group of them: all orders are at
     * one of the rows, and nothing is unmatched.
     */
    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, mode = Mode.EXCLUDE, names = "POSTGRESQL")
    void spellingsThatTheOtherDatabaseMergedAreToldApart(DatabaseKind kind) throws Exception {
        SalesDataset regions = table(DatabaseKind.POSTGRESQL, insertDatasource(DatabaseKind.POSTGRESQL), VARCHAR,
                "('East', NULL, 0)", "('east', NULL, 0)", "('North', NULL, 0)");
        long datasource = insertDatasource(kind);
        SalesDataset merged = table(kind, datasource, VARCHAR, "('East', NULL, 100)", "('east', NULL, 50)");
        SalesDataset apart = table(kind, datasource, BINARY, "('East', NULL, 100)", "('east', NULL, 50)");

        JsonNode result = json(admin.send(preview(byKey(regions, merged))), 200);

        assertThat(rows(result)).extracting(row -> row.get(1)).containsExactlyInAnyOrder("150", null, null);
        assertThat(result.at("/notices/0/code").asString()).isEqualTo("SIMILAR_GROUPS");
        assertThat(messages(result)).singleElement().asString()
                .matches("A1 有几组只差大小写或首尾空格：(East、east|east、East)。来源“B”的数据只对上了其中一部分，"
                        + "可能都算在了一组上，请统一写法。");

        JsonNode both = json(admin.send(preview(byKey(regions, apart))), 200);
        assertThat(rows(both)).containsExactlyInAnyOrder(List.of("East", "100"), List.of("east", "50"),
                Arrays.asList("North", null));
        assertThat(messages(both)).isEmpty();
    }

    /** CR-008 §5.4: otherwise a whole group would silently be at one of its spellings. */
    @ParameterizedTest
    @EnumSource(value = DatabaseKind.class, mode = Mode.EXCLUDE, names = "POSTGRESQL")
    void fieldsThatCompareDifferentlyCannotBeLinked(DatabaseKind kind) throws Exception {
        long datasource = insertDatasource(kind);
        ObjectNode template = byKey(table(kind, datasource, VARCHAR, "('East', NULL, 0)"),
                table(kind, datasource, BINARY, "('east', NULL, 5)"));

        JsonNode error = assertError(admin.send(preview(template)), 422, "REPORT_DATA_INVALID");

        assertThat(error.get("message").asString()).isEqualTo("来源“B”的“键”和 A1 的字段排序规则不同，不能关联，请联系管理员统一");
        assertThat(error.get("details")).isEqualTo(JSON.readTree(
                "{\"reason\":\"KEY_COLLATION_MISMATCH\",\"cellId\":\"x\",\"sourceId\":\"b\"}"));
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        publish(report);
        JsonNode masked = assertError(loginAs(insertUser(Role.VIEWER)).send(render(report)), 422, "REPORT_DATA_INVALID");
        assertThat(masked.get("message").asString()).isEqualTo("报表需要所有者处理");
        assertThat(masked.has("details")).isFalse();
    }

    // ---- long notices ----------------------------------------------------------------------------------

    /** The notice of 1,024 spellings has to fit into a cell of the file, or the administrator could not export. */
    @Test
    void aReportWithManySpellingsOfATextCanBeExported() throws Exception {
        String text = "abcdefghij" + "x".repeat(30);
        SalesDataset regions = table(DatabaseKind.POSTGRESQL, insertDatasource(DatabaseKind.POSTGRESQL), VARCHAR,
                IntStream.range(0, 1024).mapToObj(bits -> {
                    StringBuilder spelling = new StringBuilder(text);
                    IntStream.range(0, 10).filter(i -> (bits >> i & 1) == 1)
                            .forEach(i -> spelling.setCharAt(i, Character.toUpperCase(text.charAt(i))));
                    return "('" + spelling + "', NULL, 0)";
                }).toArray(String[]::new));
        SalesDataset orders = table(DatabaseKind.MYSQL, insertDatasource(DatabaseKind.MYSQL), VARCHAR,
                "('" + text + "', NULL, 100)");

        String message = exportedNotice(byKey(regions, orders));

        assertThat(message).startsWith("A1 有几组只差大小写或首尾空格：").contains(" 等 1024 种。来源“B”的数据");
    }

    /** Below the key of A 48 groups of B, so that ten combinations of long values are more than a cell of the file holds. */
    @Test
    void aReportWithManyLongValuesWithoutARowCanBeExported() throws Exception {
        long datasource = insertDatasource(DatabaseKind.POSTGRESQL);
        SalesDataset regions = table(DatabaseKind.POSTGRESQL, datasource, "varchar(100)", "('a', NULL, 0)");
        SalesDataset orders = table(DatabaseKind.POSTGRESQL, datasource, "varchar(100)", IntStream.range(0, 11)
                .mapToObj(i -> "('" + (char) ('a' + i) + "\uD83D\uDE00".repeat(90) + "', NULL, 1)").toArray(String[]::new));
        ObjectNode template = byKey(regions, orders);
        ArrayNode cells = (ArrayNode) template.get("cells");
        ((ObjectNode) cells.get(1)).put("column", 50);
        for (int column = 2; column < 50; column++) {
            cells.add(json("""
                    {'id':'g%d','row':1,'column':%d,'expand':'DOWN','content':{'type':'GROUP','sourceId':'b',
                     'fieldId':%d,'direction':'ASC'}}""".formatted(column, column, orders.field("k"))));
        }
        template.put("columnCount", 50);

        String message = exportedNotice(template);

        assertThat(message).startsWith("来源“B”有 11 组“键、键、").endsWith("…。" + TOTALS);
    }

    /** The only one, the same on the page and in the file. */
    private String exportedNotice(ObjectNode template) throws Exception {
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        List<String> messages = messages(json(admin.send(render(report)), 200));
        assertThat(messages).hasSize(1);
        assertThat(footer(admin, report)).isEqualTo(messages);
        return messages.getFirst();
    }

    // ---- values --------------------------------------------------------------------------------------

    /** Several notes for a key that has no row are nobody's problem; for one with a row there is none to choose. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void severalValuesOfALinkedSourceMatterOnlyInARow(DatabaseKind kind) throws Exception {
        long datasource = insertDatasource(kind);
        SalesDataset orders = table(kind, datasource, VARCHAR, "('a', 'one', 1)", "('a', 'one', 2)", "('b', 'two', 4)",
                "('b', 'three', 8)");
        ObjectNode shownA = withNotes(byKey(table(kind, datasource, VARCHAR, "('a', NULL, 0)"), orders), orders);
        ObjectNode shownB = withNotes(byKey(table(kind, datasource, VARCHAR, "('a', NULL, 0)", "('b', NULL, 0)"), orders),
                orders);

        JsonNode result = json(admin.send(preview(shownA)), 200);
        assertThat(rows(result)).containsExactly(List.of("a", "3", "one"));
        assertThat(messages(result)).containsExactly("来源“B”有 1 组“键”在表里没有对应的行：b。" + TOTALS);

        JsonNode error = assertError(admin.send(preview(shownB)), 422, "REPORT_DATA_INVALID");
        assertThat(error.get("details")).isEqualTo(JSON.readTree(
                "{\"reason\":\"VALUE_NOT_UNIQUE\",\"cellId\":\"note\",\"sourceId\":\"b\"}"));
        assertThat(error.get("message").asString()).startsWith("C1 取的“说明”").doesNotContain("two", "three");
    }

    /** The regions across the page and the months down, so that a notice needs both. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void groupsToTheRightAreLinkedAlike(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        SalesDataset regions = regions(kind);
        ObjectNode template = json("""
                {'templateVersion':1,'rowCount':3,'columnCount':2,'sources':[
                 {'id':'r','name':'区域','datasetId':%d,'filters':[{'fieldId':%d,'operator':'NE','values':['西部']}]},
                 {'id':'s','name':'订单','datasetId':%d,'filters':[{'fieldId':%d,'operator':'BETWEEN',
                  'values':['2026-05-01','2026-06-30']}],'links':[{'fieldId':%d,'cellId':'x'}]}],'cells':[
                 {'id':'x','row':1,'column':2,'expand':'RIGHT','content':{'type':'GROUP','sourceId':'r','fieldId':%d,
                  'direction':'ASC'}},
                 {'id':'m','row':2,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'s','fieldId':%d,
                  'timeGrain':'MONTH','direction':'ASC'}},
                 {'id':'v','row':2,'column':2,'content':{'type':'AGGREGATE','sourceId':'s','fieldId':%d,
                  'aggregation':'SUM'}},
                 {'id':'t','row':3,'column':2,'content':{'type':'AGGREGATE','sourceId':'s','fieldId':%d,
                  'aggregation':'SUM'}}]}""".formatted(regions.datasetId(), regions.field("region_name"),
                sales.datasetId(), sales.field("order_date"), sales.field("region"), regions.field("region_name"),
                sales.field("order_date"), sales.field("amount"), sales.field("amount")));

        JsonNode result = json(admin.send(preview(template)), 200);

        Map<String, String> cells = cells(result);
        assertThat(result.get("columnCount").asInt()).isEqualTo(5);
        Map<String, List<String>> byRegion = Stream.of("B", "C", "D", "E").collect(Collectors.toMap(
                column -> cells.get(column + 1), column -> List.of(cells.get(column + 2), cells.get(column + 3))));
        assertThat(byRegion).hasSize(4).containsEntry("华东", List.of("80159.9", "103974.7"))
                .containsEntry("华中", List.of("69414.7", "51948.1"));
        assertThat(messages(result)).containsExactly(
                "来源“订单”有 2 组“订单日期、区域”在表里没有对应的行：2026-05 / 西部、2026-06 / 西部。" + TOTALS);
    }

    /** The same parameter in two sources, a month earlier in one of them. */
    @ParameterizedTest
    @EnumSource(DatabaseKind.class)
    void oneMonthParameterAsThisMonthAndTheLast(DatabaseKind kind) throws Exception {
        SalesDataset sales = sales(kind);
        Sample sample = sample("t3-multi-source.json");
        ObjectNode template = (ObjectNode) remapSample(sample.template(), Map.of(1L, sales, 2L, regions(kind)));
        removeFormulas(template);
        template.set("parameters", json("""
                {'x':[{'id':'p','name':'月份','type':'MONTH','required':true}]}""").get("x"));
        String filter = "{'x':[{'fieldId':" + sales.field("order_date") + ",'operator':'BETWEEN','parameterId':'p'%s}]}";
        ((ObjectNode) template.at("/sources/1")).set("filters", json(filter.formatted("")).get("x"));
        ((ObjectNode) template.at("/sources/2")).set("filters",
                json(filter.formatted(",'dateOffset':{'unit':'MONTH','amount':-1}")).get("x"));

        assertMatches(sample, json(admin.send(preview(template, Map.of("p", "2026-06"))), 200));
        JsonNode july = json(admin.send(preview(template, Map.of("p", "2026-07"))), 200);
        assertThat(cells(july)).containsEntry("D8", "333891.7");
    }

    // ---- who sees what -------------------------------------------------------------------------------

    /** Regions without 西部 in one datasource, the orders in another. */
    private ObjectNode withoutWest(SalesDataset regions, SalesDataset sales) {
        ObjectNode template = (ObjectNode) remapSample(sample("links-cross-datasource.json").template(),
                Map.of(1L, sales, 3L, regions));
        ((ObjectNode) template.at("/sources/0")).set("filters", json("{'x':[{'fieldId':" + regions.field("region_name")
                + ",'operator':'NE','values':['西部']}]}").get("x"));
        return template;
    }

    /** CR-008 §7.2: values that are not in the table are shown to those who may see the data anyway. */
    @Test
    void onlyAdministratorsAndGrantedOwnersSeeWhatHasNoRow(CapturedOutput output) throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        SalesDataset regions = regions(DatabaseKind.MYSQL);
        ObjectNode template = withoutWest(regions, sales);
        String detailed = "来源“本月”有 1 组“区域”在表里没有对应的行：西部。" + TOTALS;
        String generic = "有 1 组数据在表里没有对应的行。" + TOTALS;
        long ownerId = insertUser(Role.EDITOR);
        long otherId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        ApiClient other = loginAs(otherId);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        int logStart = output.getAll().length();
        for (long user : new long[] {ownerId, otherId}) {
            insertGrant(sales.datasourceId(), user);
            insertGrant(regions.datasourceId(), user);
        }
        long report = json(owner.send(create(uniqueName(), template)), 201).get("id").asLong();

        assertSees(owner, report, detailed);
        assertThat(messages(json(owner.send(preview(template)), 200))).containsExactly(detailed);
        publish(report);
        assertSees(admin, report, detailed);
        assertThat(messages(json(admin.send(preview(template)), 200))).containsExactly(detailed);
        assertSees(owner, report, detailed);
        // Not even with grants for everything: the report is somebody else's.
        assertSees(other, report, generic);
        assertSees(viewer, report, generic);

        // One of the two datasources is enough to lose them.
        for (long revoked : new long[] {sales.datasourceId(), regions.datasourceId()}) {
            jdbc.sql("DELETE FROM datasource_grant WHERE user_id = ? AND datasource_id = ?").params(ownerId, revoked)
                    .update();
            assertSees(owner, report, generic);
            assertThat(assertError(owner.send(preview(template)), 403, "DATASOURCE_NOT_GRANTED").toString())
                    .doesNotContain("西部", "本月");
            insertGrant(revoked, ownerId);
        }
        assertSees(owner, report, detailed);

        assertThat(output.getAll().substring(logStart)).contains("entry=REPORT_EXPORT").doesNotContain("西部", "华东", "本月");
    }

    /** The page and the file; and that nothing of the value is anywhere else in the answer. */
    private void assertSees(ApiClient client, long report, String message) throws Exception {
        HttpResponse<String> response = client.send(render(report));
        JsonNode rendered = json(response, 200);
        assertThat(messages(rendered)).containsExactly(message);
        assertThat(cells(rendered)).containsEntry("C6", "333891.7");
        if (!message.contains("西部")) {
            assertThat(response.body()).doesNotContain("西部", "来源", "region");
        }
        assertThat(footer(client, report)).containsExactly(message);
    }

    /** CR-008 §7.2: everything about a report needs the datasources of all its sources, whichever is missing. */
    @Test
    void everySourceNeedsAGrant() throws Exception {
        SalesDataset sales = sales(DatabaseKind.POSTGRESQL);
        SalesDataset regions = regions(DatabaseKind.MYSQL);
        ObjectNode template = withoutWest(regions, sales);
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);
        long report = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(editorId, report).update();
        List<HttpRequest.Builder> requests = List.of(preview(template), create(uniqueName(), template),
                update(report, uniqueName(), template, 0), getTemplate(report), render(report), export(report),
                publishReport(report, 0));

        for (long granted : new long[] {sales.datasourceId(), regions.datasourceId()}) {
            revokeGrants(editorId);
            insertGrant(granted, editorId);
            for (HttpRequest.Builder request : requests) {
                assertThat(assertRefused(editor, request, 403, "DATASOURCE_NOT_GRANTED").has("details")).isFalse();
            }
        }
        insertGrant(sales.datasourceId(), editorId);
        assertThat(datasetsOf(report)).containsExactlyInAnyOrder(sales.datasetId(), regions.datasetId());
        assertThat(fieldsOf(report)).contains(sales.field("region"));
        for (HttpRequest.Builder request : List.of(preview(template), render(report), publishReport(report, 0))) {
            json(editor.send(request), 200);
        }
    }

    // ---- templates -----------------------------------------------------------------------------------

    private static final String VARCHAR = "varchar(40)";
    /** Of MySQL and MariaDB: the case makes a difference, unlike by default. */
    private static final String BINARY = "varchar(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin";

    /** A new table with a key, a note and an amount. */
    private SalesDataset table(DatabaseKind kind, long datasource, String keyType, String... rows) throws SQLException {
        String name = "t590_" + (TABLES.size() + 1);
        TABLES.add(Map.entry(kind, name));
        execute(kind, "CREATE TABLE sample." + name + " (k " + keyType + ", note varchar(40), amount int)");
        if (kind == DatabaseKind.POSTGRESQL) {
            execute(kind, "GRANT SELECT ON sample." + name + " TO " + SamplePg.READER);
        }
        execute(kind, "INSERT INTO sample." + name + " VALUES " + String.join(", ", rows));
        return insertTable(datasource, name, "k STRING 键", "note STRING 说明", "amount INTEGER 数量");
    }

    private static ObjectNode json(String singleQuoted) {
        return (ObjectNode) JSON.readTree(singleQuoted.replace('\'', '"'));
    }

    /** One line: the keys of source A, and next to it the sum of each of B, C, ... */
    private static ObjectNode byKey(SalesDataset owner, SalesDataset... linked) {
        ObjectNode template = json("""
                {'templateVersion':1,'rowCount':1,'columnCount':9,'sources':[{'id':'a','name':'A','datasetId':%d}],
                 'cells':[{'id':'x','row':1,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'a',
                  'fieldId':%d,'direction':'ASC'}}]}""".formatted(owner.datasetId(), owner.field("k")));
        for (int i = 0; i < linked.length; i++) {
            String id = String.valueOf((char) ('b' + i));
            ((ArrayNode) template.get("sources")).add(json("""
                    {'id':'%s','name':'%s','datasetId':%d,'links':[{'fieldId':%d,'cellId':'x'}]}"""
                    .formatted(id, id.toUpperCase(), linked[i].datasetId(), linked[i].field("k"))));
            ((ArrayNode) template.get("cells")).add(json("""
                    {'id':'sum-%s','row':1,'column':%d,'content':{'type':'AGGREGATE','sourceId':'%s','fieldId':%d,
                     'aggregation':'SUM'}}""".formatted(id, 2 + i, id, linked[i].field("amount"))));
        }
        template.put("columnCount", 1 + linked.length);
        return template;
    }

    /** The note of source B in C1. */
    private static ObjectNode withNotes(ObjectNode template, SalesDataset linked) {
        ((ArrayNode) template.get("cells")).add(json("""
                {'id':'note','row':1,'column':3,'content':{'type':'VALUE','sourceId':'b','fieldId':%d}}"""
                .formatted(linked.field("note"))));
        return template.put("columnCount", 3);
    }

    private static void removeFormulas(ObjectNode template) {
        ArrayNode kept = JSON.createArrayNode();
        template.get("cells").valueStream().filter(cell -> !cell.at("/content/type").asString().equals("FORMULA"))
                .forEach(kept::add);
        assertThat(kept.size()).isEqualTo(template.get("cells").size() - 3);
        template.set("cells", kept);
    }

    // ---- requests ------------------------------------------------------------------------------------

    private HttpRequest.Builder preview(Object template) {
        return preview(template, Map.of());
    }

    private HttpRequest.Builder preview(Object template, Map<String, ?> parameters) {
        return request("/api/reports/preview").timeout(TIMEOUT)
                .POST(body(Map.of("template", template, "parameters", parameters)));
    }

    private HttpRequest.Builder render(long report) {
        return request("/api/reports/" + report + "/render").timeout(TIMEOUT).POST(body(Map.of()));
    }

    private HttpRequest.Builder export(long report) {
        return request("/api/reports/" + report + "/export").timeout(TIMEOUT).header("Accept", XLSX).POST(body(Map.of()));
    }

    // ---- results -------------------------------------------------------------------------------------

    private static final Pattern NOTICE = Pattern.compile("来源“(.*?)”有 (\\d+) 组“(.*?)”在表里没有对应的行：(.*?)( 等)?。"
            + "合计格包含它们，按行相加的公式不包含。");

    /** The {@code expect} of the sample, but for formulas; see the README of the samples. */
    private static void assertMatches(Sample sample, JsonNode result) {
        JsonNode expect = sample.expect();
        Map<String, JsonNode> template = new HashMap<>();
        sample.template().get("cells").forEach(cell -> template.put(
                TemplateParser.cellName(cell.get("row").asInt(), cell.get("column").asInt()), cell));
        if (expect.has("rowCount")) {
            assertThat(result.get("rowCount").asInt()).isEqualTo(expect.get("rowCount").asInt());
        }
        assertThat(result.get("columnCount").asInt()).isEqualTo(expect.get("columnCount").asInt());
        Map<String, String> cells = cells(result);
        int last = result.get("rowCount").asInt();
        int added = last - sample.template().get("rowCount").asInt();
        // All of these samples have one line that repeats; what is below it has moved.
        expect.path("cells").forEachEntry((name, value) -> {
            if (!isFormula(template.get(name))) {
                String moved = name.charAt(0) + String.valueOf(Integer.parseInt(name.substring(1)) + added);
                assertThat(cells.get(moved)).as(name).isEqualTo(text(value));
            }
        });
        expect.path("rows").forEachEntry((group, rows) -> rows.forEachEntry((key, others) -> {
            int first = Integer.parseInt(group.substring(1));
            int row = IntStream.rangeClosed(first, first + added)
                    .filter(i -> key.equals(cells.get(group.charAt(0) + "" + i) == null ? ""
                            : cells.get(group.charAt(0) + "" + i)))
                    .findFirst().orElseThrow(() -> new AssertionError("no row " + key));
            others.forEachEntry((name, value) -> {
                if (!isFormula(template.get(name))) {
                    assertThat(cells.get(name.charAt(0) + "" + row)).as(name + " of " + key).isEqualTo(text(value));
                }
            });
        }));
        expect.path("sums").forEachEntry((name, value) -> {
            int first = Integer.parseInt(name.substring(1));
            BigDecimal sum = IntStream.rangeClosed(first, first + added).mapToObj(i -> cells.get(name.charAt(0) + "" + i))
                    .filter(cell -> cell != null).map(BigDecimal::new).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertThat(sum).as("sum of " + name).isEqualByComparingTo(value.asString());
        });

        List<String> messages = messages(result);
        assertThat(messages).hasSize(expect.get("notices").size());
        for (int i = 0; i < messages.size(); i++) {
            JsonNode notice = expect.get("notices").get(i);
            Matcher matcher = NOTICE.matcher(messages.get(i));
            assertThat(matcher.matches()).as(messages.get(i)).isTrue();
            String source = sample.template().get("sources").valueStream()
                    .filter(s -> s.get("id").asString().equals(notice.get("sourceId").asString())).findFirst().orElseThrow()
                    .get("name").asString();
            assertThat(matcher.group(1)).isEqualTo(source);
            assertThat(matcher.group(2)).isEqualTo(notice.get("groups").asString());
            assertThat(matcher.group(3)).isEqualTo(notice.get("fields").valueStream()
                    .map(field -> Map.of("city", "城市", "category", "品类", "region", "区域").get(field.asString()))
                    .collect(Collectors.joining("、")));
            if (notice.has("values")) {
                assertThat(matcher.group(4).split("、")).containsExactlyInAnyOrder(
                        notice.get("values").valueStream().map(JsonNode::asString).toArray(String[]::new));
            }
        }
    }

    private static boolean isFormula(JsonNode cell) {
        return cell.at("/content/type").asString().equals("FORMULA");
    }

    /** Values as texts, numbers without trailing zeros, by place. */
    private static Map<String, String> cells(JsonNode result) {
        Map<String, String> cells = new LinkedHashMap<>();
        result.get("cells").forEach(cell -> cells.put(
                TemplateParser.cellName(cell.get("row").asInt(), cell.get("column").asInt()), text(cell.get("value"))));
        return cells;
    }

    private static List<List<String>> rows(JsonNode result) {
        Map<String, String> cells = cells(result);
        return IntStream.rangeClosed(1, result.get("rowCount").asInt()).mapToObj(row -> IntStream
                .rangeClosed(1, result.get("columnCount").asInt())
                .mapToObj(column -> cells.get(TemplateParser.cellName(row, column))).toList()).toList();
    }

    private static String text(JsonNode value) {
        return value.isNull() ? null : value.isNumber() ? text(value.decimalValue()) : value.asString();
    }

    private static String text(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private static List<String> messages(JsonNode result) {
        return result.get("notices").valueStream().map(notice -> notice.get("message").asString()).toList();
    }

    private static void assertSameResult(JsonNode actual, JsonNode expected) {
        for (String part : List.of("rowCount", "columnCount", "cells", "styles", "notices")) {
            assertThat(actual.get(part)).as(part).isEqualTo(expected.get(part));
        }
    }

    /** The notices at the end of the file, below the time. */
    private List<String> footer(ApiClient client, long report) throws Exception {
        HttpResponse<byte[]> response = client.send(export(report), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        int rowCount = json(client.send(render(report)), 200).get("rowCount").asInt();
        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(response.body()))) {
            XSSFSheet sheet = workbook.getSheetAt(0);
            List<String> lines = IntStream.rangeClosed(rowCount + 1, sheet.getLastRowNum())
                    .mapToObj(row -> sheet.getRow(row).getCell(0).getStringCellValue()).toList();
            assertThat(lines).filteredOn(line -> line.startsWith("取数时间：")).hasSize(1);
            return lines.stream().filter(line -> !line.startsWith("取数时间：")).toList();
        }
    }

    // ---- databases -----------------------------------------------------------------------------------

    private static Connection superuser(DatabaseKind kind) throws SQLException {
        return switch (kind) {
            case POSTGRESQL -> SamplePg.raw(SamplePg.SUPERUSER, SamplePg.SUPERUSER_PASSWORD);
            case MYSQL -> SampleMysql.raw(SampleMysql.SUPERUSER, SampleMysql.SUPERUSER_PASSWORD);
            case MARIADB -> SampleMariaDb.admin();
        };
    }

    private static void execute(DatabaseKind kind, String sql) throws SQLException {
        try (Connection connection = superuser(kind); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
