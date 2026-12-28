package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.ByteArrayInputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import org.aibi.common.audit.AuditRecorder;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.FieldErrorItem;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnershipGuard;
import org.aibi.common.security.Role;
import org.aibi.dataset.api.DatasetDirectory;
import org.aibi.query.QueryService;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.render.ReportRenderer;
import org.aibi.report.render.ReportResult;
import org.aibi.report.template.Templates;
import org.aibi.support.ApiClient;
import org.aibi.user.api.UserDirectory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;

/** Reports over real HTTP (PRD US-96, US-97): what is stored, who sees which, and what a request may not do. */
class ReportIT extends ReportHttp {

    private static final List<String> SUMMARY_KEYS = List.of("id", "name", "description", "visibility", "ownerId",
            "ownerName", "version", "createdAt", "updatedAt");
    private static final List<String> DETAIL_KEYS = List.of("id", "name", "description", "visibility", "parameters",
            "ownerId", "ownerName", "version", "createdAt", "updatedAt");

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    ReportRepository reportRepository;

    @Autowired
    ReportUsageWriter reportUsageWriter;

    @Autowired
    DatasetDirectory datasetDirectory;

    @Autowired
    DatasetLookup datasetLookup;

    @Autowired
    UserDirectory userDirectory;

    @Autowired
    OwnershipGuard ownershipGuard;

    @Autowired
    TransactionTemplate transactionTemplate;

    @Autowired
    Clock clock;

    @Autowired
    AuditRecorder auditRecorder;

    @Autowired
    ReportRenderer reportRenderer;

    @Autowired
    QueryService queryService;

    // ---- create, read, update, delete -------------------------------------------------------------------

    @Test
    void savesTheNormalFormAndWhatItUses() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);
        Dataset dataset = openDataset();
        String name = uniqueName();

        JsonNode created = json(editor.send(request("/api/reports").POST(body(Map.of("name", "  " + name + "  ",
                "description", "about", "visibility", "ALL_USERS", "ownerId", adminId, "template",
                template(dataset))))), 201);

        // Neither the template nor anything of it, and nobody sees it yet whatever was sent.
        assertThat(created.propertyNames()).containsExactlyInAnyOrderElementsOf(DETAIL_KEYS);
        assertThat(created.get("parameters").isArray()).isTrue();
        assertThat(created.get("parameters")).isEmpty();
        long id = created.get("id").asLong();
        assertThat(created.get("name").asString()).isEqualTo(name);
        assertThat(created.get("description").asString()).isEqualTo("about");
        assertThat(created.get("visibility").asString()).isEqualTo("UNPUBLISHED");
        assertThat(created.get("ownerId").asLong()).isEqualTo(editorId);
        assertThat(created.get("ownerName").asString()).isEqualTo("Somebody");
        assertThat(created.get("version").asLong()).isZero();
        assertThat(json(editor.send(get(id)), 200)).isEqualTo(created);

        JsonNode template = json(editor.send(getTemplate(id)), 200);
        assertThat(template.propertyNames())
                .containsExactlyInAnyOrder("id", "name", "description", "version", "template");
        // No key a template without parameters did not have before: the designer would open it read-only.
        assertThat(template.get("template").propertyNames())
                .containsExactlyInAnyOrder("templateVersion", "rowCount", "columnCount", "sources", "cells");
        assertThat(template.at("/template/cells/0/id").asString()).isEqualTo("c-a1");
        assertThat(template.at("/template/cells/0/leftParent/mode").asString()).isEqualTo("AUTO");
        assertThat(template.at("/template/sources/0/filters/0/values/0").asString()).isEqualTo("secret-value");
        assertThat(JSON.readTree(jdbc.sql("SELECT template::text FROM report WHERE id = ?").param(id)
                .query(String.class).single())).isEqualTo(template.get("template"));
        assertThat(jdbc.sql("SELECT template_version FROM report WHERE id = ?").param(id).query(Integer.class).single())
                .isOne();
        assertThat(datasetsOf(id)).containsExactly(dataset.id());
        assertThat(fieldsOf(id)).containsExactly(dataset.city(), dataset.amount(), dataset.day());
    }

    @Test
    void anUpdateReplacesEverythingButTheVisibility() throws Exception {
        Dataset before = openDataset();
        Dataset after = openDataset();
        long id = createReport(before, adminId);
        publish(id);
        String name = uniqueName();
        Map<String, Object> moved = template(after.id(), List.of(Map.of("id", "x", "row", 2, "column", 3, "content",
                Map.of("type", "VALUE", "sourceId", "s1", "fieldId", after.day()))), List.of());

        JsonNode updated = json(admin.send(request("/api/reports/" + id).PUT(body(Map.of("name", name, "visibility",
                "UNPUBLISHED", "template", moved, "version", 0)))), 200);

        assertThat(updated.propertyNames()).containsExactlyInAnyOrderElementsOf(DETAIL_KEYS);
        assertThat(updated.get("parameters").isArray()).isTrue();
        assertThat(updated.get("parameters")).isEmpty();
        assertThat(updated.get("version").asLong()).isOne();
        assertThat(updated.get("name").asString()).isEqualTo(name);
        assertThat(updated.get("description").isNull()).isTrue();
        assertThat(updated.get("visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(json(admin.send(get(id)), 200)).isEqualTo(updated);
        assertThat(datasetsOf(id)).containsExactly(after.id());
        assertThat(fieldsOf(id)).containsExactly(after.day());

        // Emptied: nothing is in use any more.
        Map<String, Object> empty = Map.of("templateVersion", 1, "rowCount", 1, "columnCount", 1, "sources", List.of(),
                "cells", List.of());
        json(admin.send(update(id, name, empty, 1)), 200);
        assertThat(datasetsOf(id)).isEmpty();
        assertThat(fieldsOf(id)).isEmpty();
    }

    @Test
    void anEmptyTemplateCanBeSavedAndAReportDeleted() throws Exception {
        long id = json(admin.send(create(uniqueName(), Map.of("templateVersion", 1, "rowCount", 5, "columnCount", 5,
                "sources", List.of(), "cells", List.of()))), 201).get("id").asLong();
        long used = createReport(openDataset(), adminId);

        for (long report : List.of(id, used)) {
            assertThat(admin.send(delete(report)).statusCode()).isEqualTo(204);
            assertThat(datasetsOf(report)).isEmpty();
            assertThat(fieldsOf(report)).isEmpty();
            for (HttpRequest.Builder request : List.of(get(report), getTemplate(report), delete(report))) {
                assertThat(assertError(admin.send(request), 404, "NOT_FOUND").at("/details/resourceType").asString())
                        .isEqualTo("REPORT");
            }
        }
    }

    /** It stays readable when it does not pass the checks any more, so that it can be mended. */
    @Test
    void aStoredTemplateThatIsNotValidIsStillReturned() throws Exception {
        long id = createReport(openDataset(), adminId);
        jdbc.sql("UPDATE report SET template = '{\"templateVersion\": 9, \"old\": true}' WHERE id = ?").param(id)
                .update();

        assertThat(json(admin.send(getTemplate(id)), 200).at("/template/old").asBoolean()).isTrue();
        json(admin.send(update(id, uniqueName(), template(openDataset()), 0)), 200);
    }

    @Test
    void publishAndUnpublishToggleVisibilityAndIncrementVersionEvenWhenUnchanged() throws Exception {
        long editorId = insertUser(Role.EDITOR);
        ApiClient editor = loginAs(editorId);
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        ApiClient otherEditor = loginAs(insertUser(Role.EDITOR));
        Dataset dataset = openDataset();
        String name = uniqueName();
        long id = createReport(name, dataset, editorId);

        assertError(viewer.send(get(id)), 403, "RESOURCE_NOT_VISIBLE");
        assertError(otherEditor.send(get(id)), 403, "RESOURCE_NOT_VISIBLE");

        // UNPUBLISHED -> ALL_USERS (version 0 -> 1)
        JsonNode published = json(editor.send(publishReport(id, 0)), 200);
        assertThat(published.propertyNames()).containsExactlyInAnyOrderElementsOf(DETAIL_KEYS);
        assertThat(published.get("visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(published.get("version").asLong()).isEqualTo(1);
        assertThat(json(viewer.send(get(id)), 200)).isEqualTo(published);
        assertThat(json(otherEditor.send(get(id)), 200)).isEqualTo(published);
        assertThat(ids(json(viewer.send(request("/api/reports?q=" + name).GET()), 200))).containsExactly(id);

        // Already ALL_USERS -> still checks version, increments version to 2
        JsonNode republished = json(editor.send(publishReport(id, 1)), 200);
        assertThat(republished.get("visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(republished.get("version").asLong()).isEqualTo(2);
        assertThat(republished.get("updatedAt").asString()).isGreaterThanOrEqualTo(published.get("updatedAt").asString());

        // ALL_USERS -> UNPUBLISHED (version 2 -> 3)
        JsonNode unpublished = json(editor.send(unpublishReport(id, 2)), 200);
        assertThat(unpublished.propertyNames()).containsExactlyInAnyOrderElementsOf(DETAIL_KEYS);
        assertThat(unpublished.get("visibility").asString()).isEqualTo("UNPUBLISHED");
        assertThat(unpublished.get("version").asLong()).isEqualTo(3);
        assertError(viewer.send(get(id)), 403, "RESOURCE_NOT_VISIBLE");
        assertError(otherEditor.send(get(id)), 403, "RESOURCE_NOT_VISIBLE");
        assertThat(ids(json(viewer.send(request("/api/reports?q=" + name).GET()), 200))).isEmpty();
        assertThat(json(editor.send(get(id)), 200)).isEqualTo(unpublished);

        // Already UNPUBLISHED -> still checks version, increments version to 4
        JsonNode reunpublished = json(editor.send(unpublishReport(id, 3)), 200);
        assertThat(reunpublished.get("visibility").asString()).isEqualTo("UNPUBLISHED");
        assertThat(reunpublished.get("version").asLong()).isEqualTo(4);

        // Empty-template report (no datasets) can be published and unpublished too.
        long emptyId = json(editor.send(create(uniqueName(), Map.of("templateVersion", 1, "rowCount", 1,
                "columnCount", 1, "sources", List.of(), "cells", List.of()))), 201).get("id").asLong();
        assertThat(json(editor.send(publishReport(emptyId, 0)), 200).get("visibility").asString())
                .isEqualTo("ALL_USERS");
        assertThat(json(editor.send(unpublishReport(emptyId, 1)), 200).get("visibility").asString())
                .isEqualTo("UNPUBLISHED");
    }

    @Test
    void publishAndUnpublishValidateRequestBodyAndRejectStaleVersionsAndConcurrentRaces() throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);

        for (String action : List.of("publish", "unpublish")) {
            String path = "/api/reports/" + id + "/" + action;
            JsonNode missingVer = assertRefused(admin, request(path).POST(body(Map.of())), 400, "VALIDATION_FAILED");
            assertThat(missingVer.at("/fieldErrors/0/field").asString()).isEqualTo("version");
            JsonNode negVer = assertRefused(admin, request(path).POST(body(Map.of("version", -1))),
                    400, "VALIDATION_FAILED");
            assertThat(negVer.at("/fieldErrors/0/field").asString()).isEqualTo("version");
            assertRefused(admin, request(path).POST(HttpRequest.BodyPublishers.ofString("{")), 400, "BAD_REQUEST");
            assertRefused(admin, request(path).setHeader("Content-Type", "text/plain").POST(body(Map.of("version", 0))),
                    415, "UNSUPPORTED_MEDIA_TYPE");
            assertRefused(admin, request("/api/reports/abc/" + action).POST(body(Map.of("version", 0))),
                    400, "BAD_REQUEST");
            assertThat(assertRefused(admin, request("/api/reports/" + MISSING + "/" + action)
                    .POST(body(Map.of("version", 0))), 404, "NOT_FOUND").at("/details/resourceType").asString())
                    .isEqualTo("REPORT");
        }

        // Stale versions -> 409 VERSION_CONFLICT with currentVersion.
        json(admin.send(publishReport(id, 0)), 200);
        assertThat(assertRefused(admin, publishReport(id, 0), 409, "VERSION_CONFLICT")
                .at("/details/currentVersion").asLong()).isOne();
        assertThat(assertRefused(admin, unpublishReport(id, 0), 409, "VERSION_CONFLICT")
                .at("/details/currentVersion").asLong()).isOne();

        // Concurrent race: unpublish waits for uncommitted update, then loses with 409 VERSION_CONFLICT.
        ExecutorService requests = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> late = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.sql("UPDATE report SET name = ?, version = version + 1 WHERE id = ?").params(uniqueName(), id)
                        .update();
                Future<HttpResponse<String>> started = requests.submit(() -> admin.send(unpublishReport(id, 1)));
                awaitLockWaiters(1);
                return started;
            });
            JsonNode error = assertError(late.get(30, TimeUnit.SECONDS), 409, "VERSION_CONFLICT");
            assertThat(error.at("/details/currentVersion").asLong()).isEqualTo(2);
        } catch (Exception e) {
            requests.shutdownNow();
            throw e;
        } finally {
            requests.close();
        }
        assertThat(json(admin.send(get(id)), 200).get("visibility").asString()).isEqualTo("ALL_USERS");
    }

    // ---- refused requests ------------------------------------------------------------------------------

    @Test
    void theRequestAroundTheTemplate() throws Exception {
        long id = createReport(openDataset(), adminId);
        Map<String, Object> valid = Map.of("name", uniqueName(), "template", template(openDataset()), "version", 0);

        for (HttpRequest.Builder target : List.of(request("/api/reports"), request("/api/reports/" + id))) {
            boolean create = target.copy().GET().build().uri().getPath().equals("/api/reports");
            String method = create ? "POST" : "PUT";
            Map<String, Map<String, Object>> bodies = new LinkedHashMap<>();
            bodies.put("name", with(valid, "name", "  "));
            bodies.put("name ", with(valid, "name", "x".repeat(65)));
            bodies.put("name  ", with(valid, "name", "a\u0000b"));
            bodies.put("description", with(valid, "description", "x".repeat(501)));
            bodies.put("description ", with(valid, "description", "a\u0000b"));
            bodies.put("template", without(valid, "template"));
            if (!create) {
                bodies.put("version", without(valid, "version"));
            }
            for (Map.Entry<String, Map<String, Object>> body : bodies.entrySet()) {
                JsonNode error = assertRefused(admin, target.copy().method(method, body(body.getValue())), 400,
                        "VALIDATION_FAILED");
                assertThat(error.at("/fieldErrors/0/field").asString()).isEqualTo(body.getKey().strip());
            }
            assertRefused(admin, target.copy().method(method, HttpRequest.BodyPublishers.ofString("{")), 400,
                    "BAD_REQUEST");
            assertRefused(admin, target.copy().setHeader("Content-Type", "text/plain").method(method, body(valid)), 415,
                    "UNSUPPORTED_MEDIA_TYPE");
        }
        assertError(admin.send(request("/api/reports/abc").GET()), 400, "BAD_REQUEST");
        assertError(admin.send(request("/api/reports/0").GET()), 404, "NOT_FOUND");
        assertError(admin.send(request("/api/reports?sort=visibility,asc").GET()), 400, "VALIDATION_FAILED");
    }

    private static Map<String, Object> without(Map<String, Object> map, String key) {
        Map<String, Object> changed = new LinkedHashMap<>(map);
        changed.remove(key);
        return changed;
    }

    @Test
    void problemsOfTheTemplateAre422WithDetails() throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);
        List<Map<String, Object>> cells = List.of(
                Map.of("id", "low", "row", 2, "column", 1, "numberFormat", "0.00", "content",
                        Map.of("type", "TEXT", "text", "")),
                Map.of("id", "high", "row", 1, "column", 9, "content", Map.of("type", "TEXT", "text", "")));

        for (HttpRequest.Builder request : List.of(create(uniqueName(), template(dataset.id(), cells, List.of())),
                update(id, uniqueName(), template(dataset.id(), cells, List.of()), 0))) {
            JsonNode error = assertRefused(admin, request, 422, "REPORT_INVALID");
            assertThat(error.at("/details/problems").valueStream().map(problem -> problem.get("path").asString() + " "
                    + problem.get("cellId").asString() + " " + problem.get("reason").asString()))
                    .containsExactly("cells[1] high OUT_OF_GRID", "cells[0].numberFormat low INVALID_STRUCTURE");
            assertThat(error.get("message")).isEqualTo(error.at("/details/problems/0/message"));
            // Left out, not null.
            assertThat(error.at("/details/problems/0").propertyNames())
                    .containsExactlyInAnyOrder("path", "cellId", "reason", "message");
        }

        JsonNode large = assertRefused(admin, create(uniqueName(), with(template(dataset), "rowCount", 201)), 422,
                "REPORT_TOO_LARGE");
        assertThat(large.get("details")).isEqualTo(JSON.readTree("{\"limit\":\"TEMPLATE_ROWS\",\"max\":200}"));

        JsonNode missing = assertRefused(admin, create(uniqueName(), template(MISSING, List.of(), List.of())), 422,
                "REPORT_INVALID");
        assertThat(missing.at("/details/problems")).hasSize(1);
        assertThat(missing.at("/details/problems/0/reason").asString()).isEqualTo("DATASET_NOT_FOUND");
        assertThat(missing.at("/details/problems/0/path").asString()).isEqualTo("sources[0].datasetId");
        assertThat(missing.at("/details/problems/0/sourceId").asString()).isEqualTo("s1");
    }

    private static final Pattern FIELD_ID_JSON = Pattern.compile("\"fieldId\":(\\d+)");

    /** PostgreSQL stores none of them; without the checks each would be a 500. */
    @ParameterizedTest
    @ValueSource(strings = {"invalid/source-name-nul.json", "invalid/text-nul.json", "invalid/filter-value-nul.json",
            "invalid/formula-nul.json"})
    void nulCharactersAre422(String name) throws Exception {
        Templates.Sample sample = Templates.samples("invalid").stream().filter(s -> s.name().equals(name)).findFirst()
                .orElseThrow();
        Dataset dataset = openDataset();
        Map<String, Long> fieldIds = Map.of(
                "101", dataset.amount(),
                "102", dataset.day(),
                "104", dataset.city(),
                "105", dataset.city(),
                "107", dataset.city(),
                "110", dataset.amount());
        String withDataset = JSON.writeValueAsString(sample.template())
                .replaceAll("\"datasetId\":\\d+", "\"datasetId\":" + dataset.id());
        String template = FIELD_ID_JSON.matcher(withDataset).replaceAll(match -> {
            Long mapped = fieldIds.get(match.group(1));
            return "\"fieldId\":" + (mapped != null ? mapped : match.group(1));
        });

        JsonNode error = assertRefused(admin, create(uniqueName(), JSON.readTree(template)), 422, "REPORT_INVALID");

        assertThat(error.at("/details/problems")).hasSize(1);
        assertThat(error.at("/details/problems/0/reason")).isEqualTo(sample.expect().get("reason"));
        if (name.equals("invalid/filter-value-nul.json")) {
            assertThat(error.at("/details/problems/0/path").asString()).isEqualTo("sources[0].filters[1].values[0]");
        }
    }

    /** Neither may reach the {@code jsonb} column, on create or on update, and nothing is saved. */
    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"a\":1}", "[1]", "1e2000", "-1e2000", "1e-2000", "1e999999999"})
    void filterValuesThatAreNoStorableScalarAre422(String value) throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);

        // Replaced in the text: a Java number would not keep the notation.
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("name",
                uniqueName(), "version", 0, "template", template(dataset, "VALUE"))).replace("\"VALUE\"", value));

        for (HttpRequest.Builder request : List.of(request("/api/reports").POST(body),
                request("/api/reports/" + id).PUT(body))) {
            JsonNode error = assertRefused(admin, request, 422, "REPORT_INVALID");
            assertThat(error.at("/details/problems")).hasSize(1);
            assertThat(error.at("/details/problems/0/reason").asString()).isEqualTo("INVALID_STRUCTURE");
            assertThat(error.at("/details/problems/0/path").asString()).isEqualTo("sources[0].filters[0].values[0]");
        }
    }

    /** Step 4 catches fields of another dataset before the write, pointing to the exact path. */
    @Test
    void fieldsOfAnotherDatasetAreRefusedAndNothingIsSaved() throws Exception {
        Dataset dataset = openDataset();
        Dataset other = openDataset();
        long id = createReport(dataset, adminId);
        Map<String, Object> mixed = template(new Dataset(dataset.id(), dataset.city(), other.amount(), dataset.day()));

        for (HttpRequest.Builder request : List.of(create(uniqueName(), mixed), update(id, uniqueName(), mixed, 0))) {
            JsonNode error = assertRefused(admin, request, 422, "REPORT_INVALID");
            assertThat(error.at("/details/problems/0/reason").asString()).isEqualTo("FIELD_NOT_FOUND");
            assertThat(error.at("/details/problems/0/cellId").asString()).isEqualTo("c-a1");
            assertThat(error.at("/details/problems/0/path").asString()).isEqualTo("cells[1].content.sorts[0].fieldId");
        }
    }

    /** Steps 4 to 7 over HTTP: pre-normalization cell paths, relatedCellId, and the 30-query limit. */
    @Test
    void semanticValidationStepsFourToSevenAreEnforcedOnSave() throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);

        // Step 4: cells sent in reverse row order; date group without grain fails at its original index (cells[1]).
        Map<String, Object> missingGrain = Map.of("templateVersion", 1, "rowCount", 4, "columnCount", 4,
                "sources", List.of(Map.of("id", "s1", "name", "orders", "datasetId", dataset.id())),
                "cells", List.of(
                        Map.of("id", "c-low", "row", 4, "column", 1, "content", Map.of("type", "TEXT", "text", "end")),
                        Map.of("id", "c-top", "row", 1, "column", 1, "expand", "DOWN", "content",
                                Map.of("type", "GROUP", "sourceId", "s1", "fieldId", dataset.day()))));
        for (HttpRequest.Builder request : List.of(create(uniqueName(), missingGrain),
                update(id, uniqueName(), missingGrain, 0))) {
            JsonNode error = assertRefused(admin, request, 422, "REPORT_INVALID");
            assertThat(error.at("/details/problems")).hasSize(1);
            assertThat(error.at("/details/problems/0/reason").asString()).isEqualTo("GRAIN_REQUIRED");
            assertThat(error.at("/details/problems/0/cellId").asString()).isEqualTo("c-top");
            assertThat(error.at("/details/problems/0/path").asString()).isEqualTo("cells[1].content.timeGrain");
        }

        // Step 5: AGGREGATE under DETAIL reports UNDER_DETAIL with relatedCellId = detail cell.
        Map<String, Object> underDetail = Map.of("templateVersion", 1, "rowCount", 2, "columnCount", 3,
                "sources", List.of(Map.of("id", "s1", "name", "orders", "datasetId", dataset.id())),
                "cells", List.of(
                        Map.of("id", "c-d", "row", 1, "column", 1, "expand", "DOWN", "content",
                                Map.of("type", "DETAIL", "sourceId", "s1", "fieldId", dataset.city(), "sorts",
                                        List.of(Map.of("fieldId", dataset.day(), "direction", "ASC")))),
                        Map.of("id", "c-agg", "row", 1, "column", 2, "content",
                                Map.of("type", "AGGREGATE", "sourceId", "s1", "fieldId", dataset.amount(),
                                        "aggregation", "SUM"))));
        JsonNode underDetailError = assertRefused(admin, create(uniqueName(), underDetail), 422, "REPORT_INVALID");
        assertThat(underDetailError.at("/details/problems/0/reason").asString()).isEqualTo("UNDER_DETAIL");
        assertThat(underDetailError.at("/details/problems/0/cellId").asString()).isEqualTo("c-agg");
        assertThat(underDetailError.at("/details/problems/0/relatedCellId").asString()).isEqualTo("c-d");

        // Step 7: 31 standalone VALUE cells exceed the 30-query limit -> 422 REPORT_TOO_LARGE (QUERIES).
        List<Map<String, Object>> tooManyQueriesCells = new ArrayList<>();
        for (int row = 1; row <= 31; row++) {
            tooManyQueriesCells.add(Map.of("id", "v" + row, "row", row, "column", 1, "content",
                    Map.of("type", "VALUE", "sourceId", "s1", "fieldId", dataset.city())));
        }
        Map<String, Object> tooManyQueries = Map.of("templateVersion", 1, "rowCount", 35, "columnCount", 2,
                "sources", List.of(Map.of("id", "s1", "name", "orders", "datasetId", dataset.id())),
                "cells", tooManyQueriesCells);
        JsonNode tooLarge = assertRefused(admin, create(uniqueName(), tooManyQueries), 422, "REPORT_TOO_LARGE");
        assertThat(tooLarge.get("details")).isEqualTo(JSON.readTree("{\"limit\":\"QUERIES\",\"max\":30}"));
    }

    /** Step 9. For the numbers see {@code ReportFormulaIT}. */
    @Test
    void aFormulaIsCheckedAndStored() throws Exception {
        Dataset dataset = openDataset();
        Map<String, Object> group = Map.of("id", "c-a1", "row", 1, "column", 1, "expand", "DOWN", "content",
                Map.of("type", "GROUP", "sourceId", "s1", "fieldId", dataset.city()));
        Map<String, Object> sum = Map.of("id", "c-b1", "row", 1, "column", 2, "content",
                Map.of("type", "AGGREGATE", "sourceId", "s1", "fieldId", dataset.amount(), "aggregation", "SUM"));

        JsonNode error = assertRefused(admin, create(uniqueName(), template(dataset.id(), List.of(formula("{c-b1}"),
                sum, group), List.of())), 422, "REPORT_INVALID");
        assertThat(error.at("/details/problems")).hasSize(1);
        assertThat(error.at("/details/problems/0/reason").asString()).isEqualTo("REFERENCE_AMBIGUOUS");
        assertThat(error.at("/details/problems/0/path").asString()).isEqualTo("cells[0].content.expression");
        assertThat(error.at("/details/problems/0/relatedCellId").asString()).isEqualTo("c-b1");
        assertThat(error.get("message").asString()).isEqualTo(error.at("/details/problems/0/message").asString())
                .contains("SUM(B1)");

        Map<String, Object> template = template(dataset.id(), List.of(formula("  SUM( {c-b1} )\n"), sum, group),
                List.of());
        long id = json(admin.send(create(uniqueName(), template)), 201).get("id").asLong();

        assertThat(json(admin.send(getTemplate(id)), 200).at("/template/cells/2/content"))
                .isEqualTo(JSON.readTree("{\"type\":\"FORMULA\",\"expression\":\"SUM( {c-b1} )\"}"));
        assertThat(fieldsOf(id)).containsExactly(dataset.city(), dataset.amount());
    }

    /** In {@code B2}, below the block of the group. */
    private static Map<String, Object> formula(String expression) {
        return Map.of("id", "c-b2", "row", 2, "column", 2, "content",
                Map.of("type", "FORMULA", "expression", expression));
    }

    @Test
    void staleVersionsAreConflicts() throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);
        json(admin.send(update(id, uniqueName(), template(dataset), 0)), 200);

        assertThat(assertRefused(admin, update(id, uniqueName(), template(dataset), 0), 409, "VERSION_CONFLICT")
                .at("/details/currentVersion").asLong()).isOne();
    }

    /** Both read version 0; the second one waits for the first and must not overwrite it or its derived rows. */
    @Test
    void anUpdateThatLosesTheRaceIsAConflict() throws Exception {
        Dataset dataset = openDataset();
        long id = createReport(dataset, adminId);
        try (ExecutorService requests = Executors.newSingleThreadExecutor()) {
            Future<HttpResponse<String>> late = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.sql("UPDATE report SET visibility = 'ALL_USERS', version = version + 1 WHERE id = ?").param(id)
                        .update();
                Future<HttpResponse<String>> started = requests.submit(
                        () -> admin.send(update(id, uniqueName(), template(openDataset()), 0)));
                awaitLockWaiters(1);
                return started;
            });

            JsonNode error = assertError(late.get(30, TimeUnit.SECONDS), 409, "VERSION_CONFLICT");
            assertThat(error.at("/details/currentVersion").asLong()).isOne();
        }
        assertThat(datasetsOf(id)).containsExactly(dataset.id());
        assertThat(json(admin.send(get(id)), 200).get("visibility").asString()).isEqualTo("ALL_USERS");
    }

    /**
     * Concurrent delete between reading {@code report} and {@code report_dataset} must not clear the snapshot's
     * dataset IDs, so an owner without a grant still gets masked errors on a published report (issue #550).
     */
    @Test
    void renderKeepsRepeatableReadSnapshotAcrossConcurrentDeleteAndReleasesTransactionBeforeChecks() throws Exception {
        Dataset dataset = insertDataset(insertDatasource("GRANTED"));
        long ownerId = insertUser(Role.EDITOR);
        long id = createReport(dataset, ownerId);
        publish(id);
        // Break the stored template's first cell fieldId so rendering hits REPORT_INVALID.
        jdbc.sql("UPDATE report SET template = jsonb_set(template, '{cells,0,content,fieldId}', '999999999') WHERE id = ?")
                .param(id).update();

        AtomicInteger snapshotReads = new AtomicInteger();
        AtomicInteger datasetChecksOutsideTx = new AtomicInteger();
        ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(snapshotReads, datasetChecksOutsideTx,
                () -> jdbc.sql("DELETE FROM report WHERE id = ?").param(id).update());

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> service.render(id, null, new CurrentUser(ownerId, Role.EDITOR)));

        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(refused.getMessage()).isEqualTo("报表需要所有者处理");
        assertThat(refused.details()).isNull();
        assertThat(refused.getCause()).isNull();
        assertThat(snapshotReads.get()).isEqualTo(1);
        assertThat(datasetChecksOutsideTx.get()).isGreaterThanOrEqualTo(1);
        assertThat(datasetsOf(id)).isEmpty();
    }

    /**
     * Concurrent replacement of {@code report_dataset} between reading {@code report} and {@code report_dataset}
     * must not skip the old template's grant check in {@code update()} (issue #550).
     */
    @Test
    void updateKeepsRepeatableReadSnapshotAcrossConcurrentEditAndReleasesTransactionBeforeChecks() throws Exception {
        Dataset oldDataset = insertDataset(insertDatasource("GRANTED"));
        Dataset newDataset = openDataset();
        long ownerId = insertUser(Role.EDITOR);
        long id = createReport(oldDataset, ownerId);

        AtomicInteger snapshotReads = new AtomicInteger();
        AtomicInteger datasetChecksOutsideTx = new AtomicInteger();
        ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(snapshotReads, datasetChecksOutsideTx, () -> {
            jdbc.sql("UPDATE report SET version = version + 1 WHERE id = ?").param(id).update();
            jdbc.sql("DELETE FROM report_dataset WHERE report_id = ?").param(id).update();
            jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)")
                    .params(id, newDataset.id()).update();
        });

        ApiException refused = catchThrowableOfType(ApiException.class, () -> service.update(id,
                new ReportRequests.Update(uniqueName(), null, JSON.valueToTree(template(newDataset)), 0L),
                new CurrentUser(ownerId, Role.EDITOR)));

        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(snapshotReads.get()).isEqualTo(1);
        assertThat(datasetChecksOutsideTx.get()).isGreaterThanOrEqualTo(1);
        assertThat(datasetsOf(id)).containsExactly(newDataset.id());
    }

    /**
     * Concurrent replacement of {@code report_dataset} between reading {@code report} and {@code report_dataset}
     * must not skip the grant check in {@code publish()} (REPEATABLE READ snapshot consistency).
     */
    @Test
    void publishKeepsRepeatableReadSnapshotAcrossConcurrentEditAndReleasesTransactionBeforeChecks() throws Exception {
        Dataset oldDataset = insertDataset(insertDatasource("GRANTED"));
        Dataset newDataset = openDataset();
        long ownerId = insertUser(Role.EDITOR);
        long id = createReport(oldDataset, ownerId);

        AtomicInteger snapshotReads = new AtomicInteger();
        AtomicInteger datasetChecksOutsideTx = new AtomicInteger();
        ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(snapshotReads, datasetChecksOutsideTx, () -> {
            jdbc.sql("UPDATE report SET version = version + 1 WHERE id = ?").param(id).update();
            jdbc.sql("DELETE FROM report_dataset WHERE report_id = ?").param(id).update();
            jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)")
                    .params(id, newDataset.id()).update();
        });

        ApiException refused = catchThrowableOfType(ApiException.class, () -> service.publish(id,
                new ReportRequests.VisibilityAction(0L), new CurrentUser(ownerId, Role.EDITOR)));

        assertThat(refused).isNotNull();
        assertThat(refused.code()).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        assertThat(snapshotReads.get()).isEqualTo(1);
        assertThat(datasetChecksOutsideTx.get()).isGreaterThanOrEqualTo(1);
        assertThat(datasetsOf(id)).containsExactly(newDataset.id());
    }

    /**
     * 按人可见范围设计 §3.3: a change of the visibility, its list and the template that is committed while a report is read
     * counts for the next request, all of it. The report, its datasets and the list all belong to the state before.
     */
    @ParameterizedTest
    @EnumSource(SnapshotOutlet.class)
    void aListedReaderIsServedFromTheStateBeforeAConcurrentChange(SnapshotOutlet outlet) throws Exception {
        Dataset dataset = insertDataset(insertDatasource("GRANTED"));
        long readerId = insertUser(Role.VIEWER);
        CurrentUser reader = new CurrentUser(readerId, Role.VIEWER);
        long id = createReport(dataset, insertUser(Role.EDITOR));
        setText(id, "before");
        setVisibility(id, ReportVisibility.SPECIFIC_USERS);
        insertVisibleUsers(id, readerId);

        ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(new AtomicInteger(), new AtomicInteger(),
                () -> {
                    setText(id, "after");
                    setVisibility(id, ReportVisibility.UNPUBLISHED);
                    jdbc.sql("DELETE FROM report_visibility_user WHERE report_id = ?").param(id).update();
                    jdbc.sql("DELETE FROM report_dataset WHERE report_id = ?").param(id).update();
                });

        outlet.assertServes(service, id, reader, "before");
        assertThat(refusal(() -> outlet.run(service, id, reader))).isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
    }

    /** The other way round: opened to the reader, and at the same time the template changed to what they may see. */
    @ParameterizedTest
    @EnumSource(SnapshotOutlet.class)
    void anUnlistedReaderIsRefusedByTheStateBeforeAConcurrentChange(SnapshotOutlet outlet) throws Exception {
        long readerId = insertUser(Role.VIEWER);
        CurrentUser reader = new CurrentUser(readerId, Role.VIEWER);
        for (ReportVisibility before : List.of(ReportVisibility.SPECIFIC_USERS, ReportVisibility.UNPUBLISHED)) {
            long id = createReport(insertDataset(insertDatasource("GRANTED")), insertUser(Role.EDITOR));
            setText(id, "secret");
            setVisibility(id, before);
            AtomicInteger writes = new AtomicInteger();
            ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(new AtomicInteger(),
                    new AtomicInteger(), () -> {
                        if (writes.getAndIncrement() == 0) {
                            setText(id, "harmless");
                            setVisibility(id, ReportVisibility.SPECIFIC_USERS);
                            insertVisibleUsers(id, readerId);
                        }
                    });

            assertThat(refusal(() -> outlet.run(service, id, reader))).as("before: %s", before)
                    .isEqualTo(ErrorCode.RESOURCE_NOT_VISIBLE);
            outlet.assertServes(service, id, reader, "harmless");
        }
    }

    /** A draft whose owner has no grant, published while it is read: the grant is still checked, for its datasets. */
    @ParameterizedTest
    @EnumSource(SnapshotOutlet.class)
    void aDraftPublishedWhileItIsReadStillNeedsTheGrant(SnapshotOutlet outlet) throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        CurrentUser owner = new CurrentUser(ownerId, Role.EDITOR);
        long id = createReport(insertDataset(insertDatasource("GRANTED")), ownerId);
        setText(id, "text");
        ReportService service = serviceWithConcurrentWriteBeforeDatasetIds(new AtomicInteger(), new AtomicInteger(),
                () -> setVisibility(id, ReportVisibility.SPECIFIC_USERS));

        assertThat(refusal(() -> outlet.run(service, id, owner))).isEqualTo(ErrorCode.DATASOURCE_NOT_GRANTED);
        outlet.assertServes(service, id, owner, "text");
    }

    /** What hands out data of a saved report. Without a query: the only cell is a text, the parameter has no options. */
    enum SnapshotOutlet {
        RENDER, EXPORT, PARAMETER_VALUES;

        Object run(ReportService service, long report, CurrentUser reader) {
            return switch (this) {
                case RENDER -> service.render(report, null, reader);
                case EXPORT -> service.export(report, null, reader);
                case PARAMETER_VALUES -> service.listParameterValues(report, "p-before", null, reader);
            };
        }

        void assertServes(ReportService service, long report, CurrentUser reader, String text) throws Exception {
            if (this == PARAMETER_VALUES) {
                // Past every access check: the parameter of that template is there, but offers no values.
                ValidationFailedException refused = catchThrowableOfType(ValidationFailedException.class,
                        () -> service.listParameterValues(report, "p-" + text, null, reader));
                assertThat(refused).isNotNull();
                assertThat(refused.fieldErrors()).extracting(FieldErrorItem::code)
                        .containsExactly(FieldErrorItem.TYPE_MISMATCH);
                return;
            }
            Object result = run(service, report, reader);
            if (result instanceof ReportResult rendered) {
                assertThat(rendered.cells()).extracting(ReportResult.Cell::value).containsExactly(text);
            } else {
                byte[] file = ((ReportService.ReportFile) result).content();
                try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(file))) {
                    assertThat(workbook.getSheetAt(0).getRow(0).getCell(0).getStringCellValue()).isEqualTo(text);
                }
            }
        }
    }

    /** A template with one text cell and one parameter, named after it, past the service. */
    private void setText(long report, String text) {
        jdbc.sql("UPDATE report SET template = ?::jsonb WHERE id = ?").params(JSON.writeValueAsString(Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1, "sources", List.of(),
                "parameters", List.of(Map.of("id", "p-" + text, "name", "month", "type", "MONTH")),
                "cells", List.of(Map.of("id", "c-a1", "row", 1, "column", 1, "content",
                        Map.of("type", "TEXT", "text", text))))), report).update();
    }

    private static ErrorCode refusal(ThrowingCallable request) {
        ApiException refused = catchThrowableOfType(ApiException.class, request);
        assertThat(refused).as("refused").isNotNull();
        return refused.code();
    }

    private ReportService serviceWithConcurrentWriteBeforeDatasetIds(AtomicInteger snapshotReads,
            AtomicInteger datasetChecksOutsideTx, Runnable concurrentWrite) {
        ReportQueries interceptingQueries = new ReportQueries(jdbc) {
            @Override
            List<Long> findDatasetIds(long reportId) {
                snapshotReads.incrementAndGet();
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
                assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                        .isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
                ExecutorService concurrent = Executors.newSingleThreadExecutor();
                try {
                    concurrent.submit(() -> new TransactionTemplate(transactionManager)
                            .executeWithoutResult(status -> concurrentWrite.run())).get(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    concurrent.shutdownNow();
                    throw new IllegalStateException("concurrent write failed", e);
                } finally {
                    concurrent.close();
                }
                return super.findDatasetIds(reportId);
            }
        };
        DatasetDirectory assertingDatasets = new DatasetDirectory() {
            private void assertNoActiveTransaction() {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                datasetChecksOutsideTx.incrementAndGet();
            }

            @Override
            public Map<Long, String> findNames(Collection<Long> datasetIds) {
                assertNoActiveTransaction();
                return datasetDirectory.findNames(datasetIds);
            }

            @Override
            public void requireUsable(CurrentUser user, long datasetId) {
                assertNoActiveTransaction();
                datasetDirectory.requireUsable(user, datasetId);
            }

            @Override
            public Set<Long> findUsable(CurrentUser user, Collection<Long> datasetIds) {
                assertNoActiveTransaction();
                return datasetDirectory.findUsable(user, datasetIds);
            }

            @Override
            public Set<Long> findIdsByDatasource(long datasourceId) {
                assertNoActiveTransaction();
                return datasetDirectory.findIdsByDatasource(datasourceId);
            }
        };
        return new ReportService(reportRepository, interceptingQueries, reportUsageWriter, assertingDatasets,
                datasetLookup, userDirectory, ownershipGuard, transactionTemplate, clock, JSON, auditRecorder,
                reportRenderer, queryService);
    }

    // ---- who sees which ----------------------------------------------------------------------------------

    /** Rows and total of the list and the detail say what {@link ReportAccess#canSee} says, for every combination. */
    @ParameterizedTest
    @EnumSource(Role.class)
    void listAndDetailShowTheSameReports(Role role) throws Exception {
        String prefix = uniqueName();
        long readerId = insertUser(role);
        long otherId = insertUser(Role.EDITOR);
        long somebodyElse = insertUser(role);
        Dataset dataset = openDataset();
        ApiClient reader = loginAs(readerId);
        List<Long> visible = new ArrayList<>();
        // Two digits, they are sorted by name below.
        int n = 10;
        for (VisibilityCase c : VisibilityCase.of(role)) {
            long id = createReport(prefix + n++, dataset, c.owner() ? readerId : otherId);
            setVisibility(id, c.visibility());
            // Always somebody on the list, who must not count for the reader.
            insertVisibleUsers(id, somebodyElse);
            if (c.onList()) {
                insertVisibleUsers(id, readerId);
            }
            if (c.visible()) {
                visible.add(id);
                assertThat(json(reader.send(get(id)), 200).get("visibility").asString())
                        .isEqualTo(c.visibility().name());
            } else {
                JsonNode error = assertError(reader.send(get(id)), 403, "RESOURCE_NOT_VISIBLE");
                assertThat(error.get("message").asString()).isEqualTo("你没有权限查看这份报表");
                assertThat(error.has("details")).isFalse();
            }
        }
        assertThat(visible).hasSize(switch (role) {
            case ADMIN -> 12;
            case EDITOR -> 9;
            case VIEWER -> 6;
        });

        JsonNode page = json(reader.send(request("/api/reports?sort=name,asc&q=" + prefix).GET()), 200);
        assertThat(ids(page)).isEqualTo(visible);
        assertThat(page.get("total").asInt()).isEqualTo(visible.size());
        assertThat(page.at("/items/0").propertyNames()).containsExactlyInAnyOrderElementsOf(SUMMARY_KEYS);
        JsonNode detail = json(reader.send(get(visible.getFirst())), 200);
        assertThat(detail.propertyNames()).containsExactlyInAnyOrderElementsOf(DETAIL_KEYS);
        assertThat(detail.get("parameters")).isEmpty();
        for (String key : SUMMARY_KEYS) {
            assertThat(detail.get(key)).as("summary vs detail field %s", key).isEqualTo(page.at("/items/0").get(key));
        }
        // How many are on the list: only for whoever may change it, and only while it counts.
        for (JsonNode item : page.get("items")) {
            boolean counted = item.get("visibility").asString().equals("SPECIFIC_USERS")
                    && (role == Role.ADMIN || (role == Role.EDITOR && item.get("ownerId").asLong() == readerId));
            Integer count = counted ? visibleUsersOf(item.get("id").asLong()).size() : null;
            assertVisibility(item, item.get("visibility").asString(), count);
            assertVisibility(json(reader.send(get(item.get("id").asLong())), 200), item.get("visibility").asString(),
                    count);
        }

        JsonNode second = json(reader.send(request("/api/reports?sort=name,desc&size=1&page=2&q=" + prefix).GET()), 200);
        assertThat(ids(second)).containsExactly(visible.get(visible.size() - 2));
        assertThat(second.get("total").asInt()).isEqualTo(visible.size());

        // Without a search text the condition is the only one.
        JsonNode all = json(reader.send(request("/api/reports?sort=createdAt,desc&size=100").GET()), 200);
        assertThat(ids(all)).containsAll(visible);
        assertThat(all.get("items").valueStream()).allSatisfy(item -> assertThat(ReportAccess.canSee(
                new CurrentUser(readerId, role), ReportVisibility.valueOf(item.get("visibility").asString()),
                item.get("ownerId").asLong(), visibleUsersOf(item.get("id").asLong()).contains(readerId))).isTrue());
    }

    /**
     * 按人可见范围设计 §2.4: a draft needs the grant, a published report does not, also when it is for specific users
     * only. Nothing here reaches a database: no cell uses the source, and the parameter does not exist.
     */
    @Test
    void withoutAGrantTheOwnerSeesTheResultForSpecificUsersButNotOfADraft() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        Dataset dataset = insertDataset(insertDatasource("GRANTED"));
        long report = json(admin.send(create(uniqueName(), template(dataset.id(), List.of(Map.of("id", "c-a1", "row", 1,
                "column", 1, "content", Map.of("type", "TEXT", "text", "ok"))), List.of()))), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, report).update();
        String path = "/api/reports/" + report;
        HttpRequest.Builder render = request(path + "/render").POST(body(Map.of()));
        HttpRequest.Builder export = request(path + "/export").POST(body(Map.of()));
        HttpRequest.Builder values = request(path + "/parameters/p-none/values").GET();

        for (HttpRequest.Builder request : List.of(render, export, values)) {
            assertRefused(owner, request, 403, "DATASOURCE_NOT_GRANTED");
        }

        setVisibility(report, ReportVisibility.SPECIFIC_USERS);
        assertThat(json(owner.send(render), 200).at("/cells/0/value").asString()).isEqualTo("ok");
        assertThat(owner.send(export).statusCode()).isEqualTo(200);
        assertThat(assertError(owner.send(values), 404, "NOT_FOUND").at("/details/resourceType").asString())
                .isEqualTo("REPORT_PARAMETER");
    }

    /**
     * openapi {@code VisibleUserCount}: every row of the list, only while it counts. Saving and the two shortcuts leave
     * the list alone.
     */
    @Test
    void theNumberOfVisibleUsersFollowsTheListAndSurvivesEveryWrite() throws Exception {
        String name = uniqueName();
        long ownerId = insertUser(Role.EDITOR);
        long[] listed = {insertUser(Role.VIEWER), insertUser(Role.EDITOR), insertUser(Role.ADMIN)};
        jdbc.sql("UPDATE app_user SET enabled = false WHERE id = ?").param(listed[0]).update();
        Dataset dataset = openDataset();
        ApiClient owner = loginAs(ownerId);
        JsonNode created = json(owner.send(request("/api/reports").POST(body(Map.of("name", name, "template",
                template(dataset), "visibility", "SPECIFIC_USERS")))), 201);
        assertVisibility(created, "UNPUBLISHED", null);
        long report = created.get("id").asLong();

        setVisibility(report, ReportVisibility.SPECIFIC_USERS);
        for (Integer count : List.of(0, 3)) {
            if (count > 0) {
                insertVisibleUsers(report, listed);
            }
            for (ApiClient manager : List.of(owner, admin)) {
                assertVisibility(json(manager.send(get(report)), 200), "SPECIFIC_USERS", count);
                assertVisibility(json(manager.send(request("/api/reports?q=" + name).GET()), 200).at("/items/0"),
                        "SPECIFIC_USERS", count);
            }
        }

        JsonNode saved = json(owner.send(request("/api/reports/" + report).PUT(body(Map.of("name", name, "template",
                template(dataset), "version", 0, "visibility", "ALL_USERS")))), 200);
        assertVisibility(saved, "SPECIFIC_USERS", 3);
        assertVisibility(json(owner.send(publishReport(report, 1)), 200), "ALL_USERS", null);
        assertVisibility(json(owner.send(get(report)), 200), "ALL_USERS", null);
        setVisibility(report, ReportVisibility.SPECIFIC_USERS);
        assertVisibility(json(owner.send(unpublishReport(report, 2)), 200), "UNPUBLISHED", null);
        assertVisibility(json(owner.send(request("/api/reports?q=" + name).GET()), 200).at("/items/0"), "UNPUBLISHED",
                null);
        assertThat(visibleUsersOf(report)).containsExactly(listed[0], listed[1], listed[2]);
        assertThat(jdbc.sql("""
                SELECT details ->> 'visibilityFrom' FROM audit_log
                 WHERE target_id = ? AND target_type = 'REPORT' AND action IN ('REPORT_PUBLISHED', 'REPORT_UNPUBLISHED')
                 ORDER BY id""").param(report).query(String.class).list())
                .containsExactly("SPECIFIC_USERS", "SPECIFIC_USERS");
    }

    /** @param count {@code null}: not in the JSON at all */
    private static void assertVisibility(JsonNode report, String visibility, Integer count) {
        assertThat(report.get("visibility").asString()).isEqualTo(visibility);
        assertThat(report.has("visibleUserCount")).isEqualTo(count != null);
        if (count != null) {
            assertThat(report.get("visibleUserCount").asInt()).isEqualTo(count);
        }
    }

    /** From the next request of the same session on. */
    @Test
    void anOwnerWhoBecomesAViewerKeepsOnlyWhatIsOpenToThem() throws Exception {
        long ownerId = insertUser(Role.EDITOR);
        String prefix = uniqueName();
        Dataset dataset = openDataset();
        long unpublished = createReport(prefix + "a", dataset, ownerId);
        long published = createReport(prefix + "b", dataset, ownerId);
        publish(published);
        long specific = createReport(prefix + "c", dataset, ownerId);
        setVisibility(specific, ReportVisibility.SPECIFIC_USERS);
        ApiClient owner = loginAs(ownerId);
        json(owner.send(getTemplate(unpublished)), 200);

        jdbc.sql("UPDATE app_user SET role = 'VIEWER' WHERE id = ?").param(ownerId).update();

        assertError(owner.send(get(unpublished)), 403, "RESOURCE_NOT_VISIBLE");
        json(owner.send(get(published)), 200);
        JsonNode page = json(owner.send(request("/api/reports?q=" + prefix).GET()), 200);
        assertThat(ids(page)).containsExactly(published);
        assertThat(page.get("total").asInt()).isOne();
        assertError(owner.send(get(specific)), 403, "RESOURCE_NOT_VISIBLE");
        // An ADMIN puts them on the list of their own report: they may look at it again, nothing else.
        json(admin.send(saveVisibility(specific, ReportVisibility.SPECIFIC_USERS, List.of(ownerId), 0)), 200);
        assertVisibility(json(owner.send(get(specific)), 200), "SPECIFIC_USERS", null);
        assertThat(ids(json(owner.send(request("/api/reports?sort=name,asc&q=" + prefix).GET()), 200)))
                .containsExactly(published, specific);
        for (long report : List.of(unpublished, published, specific)) {
            for (HttpRequest.Builder request : List.of(getTemplate(report),
                    update(report, uniqueName(), template(dataset), 0), delete(report),
                    publishReport(report, 0), unpublishReport(report, 0), getVisibility(report),
                    saveVisibility(report, ReportVisibility.UNPUBLISHED, List.of(), 0))) {
                assertRefused(owner, request, 403, "FORBIDDEN");
            }
        }

        jdbc.sql("UPDATE app_user SET role = 'EDITOR' WHERE id = ?").param(ownerId).update();
        json(owner.send(getTemplate(unpublished)), 200);
        assertVisibility(json(owner.send(get(specific)), 200), "SPECIFIC_USERS", 1);
    }

    // ---- who may do what ----------------------------------------------------------------------------------

    /** PRD §2.3, cases 1 to 5, for the writes, the visibility, and reading the template. */
    @ParameterizedTest
    @CsvSource({"PUT", "DELETE", "GET", "PUBLISH", "UNPUBLISH", "GET_VISIBILITY", "PUT_VISIBILITY"})
    void onlyTheOwnerAndAdministrators(String method) throws Exception {
        Dataset dataset = openDataset();
        long ownerId = insertUser(Role.EDITOR);
        long id = createReport(dataset, ownerId);
        HttpRequest.Builder request = switch (method) {
            case "PUT" -> update(id, uniqueName(), template(dataset), 0);
            case "DELETE" -> delete(id);
            case "PUBLISH" -> publishReport(id, 0);
            case "UNPUBLISH" -> unpublishReport(id, 0);
            case "GET_VISIBILITY" -> getVisibility(id);
            case "PUT_VISIBILITY" -> saveVisibility(id, ReportVisibility.SPECIFIC_USERS, List.of(), 0);
            default -> getTemplate(id);
        };
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        ApiClient otherEditor = loginAs(insertUser(Role.EDITOR));

        assertRefused(new ApiClient(port).withCsrf(), request, 401, "UNAUTHENTICATED");
        if (!method.startsWith("GET")) {
            assertRefused(new ApiClient(port), request, 403, "CSRF_INVALID");
        }
        assertRefused(viewer, request, 403, "FORBIDDEN");
        assertRefused(otherEditor, request, 403, "RESOURCE_NOT_VISIBLE");
        publish(id);
        assertRefused(viewer, request, 403, "FORBIDDEN");
        assertRefused(otherEditor, request, 403, "FORBIDDEN");
        assertRefused(otherEditor, switch (method) {
            case "PUBLISH" -> publishReport(MISSING, 0);
            case "UNPUBLISH" -> unpublishReport(MISSING, 0);
            case "GET_VISIBILITY" -> getVisibility(MISSING);
            case "PUT_VISIBILITY" -> saveVisibility(MISSING, ReportVisibility.SPECIFIC_USERS, List.of(), 0);
            default -> update(MISSING, uniqueName(), template(dataset), 0);
        }, 404, "NOT_FOUND");

        assertThat(loginAs(ownerId).send(request).statusCode()).isIn(200, 204);
        long another = createReport(dataset, ownerId);
        assertThat(admin.send(switch (method) {
            case "PUT" -> update(another, uniqueName(), template(dataset), 0);
            case "DELETE" -> delete(another);
            case "PUBLISH" -> publishReport(another, 0);
            case "UNPUBLISH" -> unpublishReport(another, 0);
            case "GET_VISIBILITY" -> getVisibility(another);
            case "PUT_VISIBILITY" -> saveVisibility(another, ReportVisibility.SPECIFIC_USERS, List.of(), 0);
            default -> getTemplate(another);
        }).statusCode()).isIn(200, 204);
        if (!method.equals("DELETE")) {
            assertThat(jdbc.sql("SELECT owner_id FROM report WHERE id = ?").param(another).query(Long.class).single())
                    .isEqualTo(ownerId);
        }
    }

    @Test
    void viewersAndStrangersCreateNothing() throws Exception {
        HttpRequest.Builder request = create(uniqueName(), template(openDataset()));

        assertRefused(new ApiClient(port).withCsrf(), request, 401, "UNAUTHENTICATED");
        assertRefused(new ApiClient(port), request, 403, "CSRF_INVALID");
        assertRefused(loginAs(insertUser(Role.VIEWER)), request, 403, "FORBIDDEN");
        assertError(new ApiClient(port).send(request("/api/reports").GET()), 401, "UNAUTHENTICATED");
        assertError(new ApiClient(port).send(request("/api/reports/1").GET()), 401, "UNAUTHENTICATED");
    }

    @Test
    void savesParametersReturnsSafeParameterSummariesAndPersistsOptionSourceUsage() throws Exception {
        Dataset sourceDs = openDataset();
        Dataset optionDs = openDataset();
        Map<String, Object> tpl = Map.of(
                "templateVersion", 1,
                "rowCount", 1,
                "columnCount", 1,
                "parameters", List.of(
                        Map.of("id", "p-amt", "name", " 金额 ", "type", "SINGLE_SELECT", "required", true,
                                "optionSource", Map.of("datasetId", optionDs.id(), "fieldId", optionDs.amount()),
                                "defaultValue", Map.of("mode", "FIXED", "value", 100)),
                        Map.of("id", "p-month", "name", "月份", "type", "MONTH", "required", false,
                                "defaultValue", Map.of("mode", "RELATIVE", "preset", "LAST_MONTH"))),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sourceDs.id())),
                "cells", List.of());

        HttpResponse<String> createdResp = admin.send(create(uniqueName(), tpl));
        JsonNode created = json(createdResp, 201);
        long reportId = created.get("id").asLong();

        // Parameter summaries include inferred valueType and hasOptions, but NEVER expose optionSource IDs.
        assertThat(createdResp.body()).doesNotContain("optionSource", "datasetId", "fieldId");
        JsonNode params = created.get("parameters");
        assertThat(params).hasSize(2);
        assertThat(params.get(0).get("id").asString()).isEqualTo("p-amt");
        assertThat(params.get(0).get("name").asString()).isEqualTo("金额");
        assertThat(params.get(0).get("type").asString()).isEqualTo("SINGLE_SELECT");
        assertThat(params.get(0).get("valueType").asString()).isEqualTo("DECIMAL");
        assertThat(params.get(0).get("required").asBoolean()).isTrue();
        assertThat(params.get(0).get("hasOptions").asBoolean()).isTrue();
        assertThat(params.get(0).at("/defaultValue/mode").asString()).isEqualTo("FIXED");
        assertThat(params.get(0).at("/defaultValue/value").asInt()).isEqualTo(100);

        assertThat(params.get(1).get("id").asString()).isEqualTo("p-month");
        assertThat(params.get(1).has("valueType")).isFalse();
        assertThat(params.get(1).get("required").asBoolean()).isFalse();
        assertThat(params.get(1).get("hasOptions").asBoolean()).isFalse();
        assertThat(params.get(1).at("/defaultValue/preset").asString()).isEqualTo("LAST_MONTH");

        // GET /api/reports/{id} matches and report_dataset + report_field_usage cover optionSource.
        assertThat(json(admin.send(get(reportId)), 200)).isEqualTo(created);
        assertThat(datasetsOf(reportId)).containsExactlyInAnyOrder(sourceDs.id(), optionDs.id());
        assertThat(fieldsOf(reportId)).containsExactly(optionDs.amount());
    }
}
