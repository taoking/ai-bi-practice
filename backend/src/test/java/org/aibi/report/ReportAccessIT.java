package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import tools.jackson.databind.JsonNode;

/**
 * What an EDITOR without a grant for a datasource may do with their own reports, over real HTTP (PRD US-95, CR-008 §7.2,
 * 架构 §2.15.3): see its name and delete it, but neither read the template nor save one.
 */
@ExtendWith(OutputCaptureExtension.class)
class ReportAccessIT extends ReportHttp {

    /**
     * The {@code REQUIRED} endpoints, and what whoever may use the datasource gets: also the answers that come after the
     * grant in the order of the checks (openapi), which must not show without one.
     */
    enum Outlet {
        CREATE(201, null),
        /** No cell uses the source, its dataset counts all the same. */
        CREATE_UNUSED_SOURCE(201, null),
        CREATE_UNKNOWN_FIELD(422, "REPORT_INVALID"),
        CREATE_NUL_IN_FILTER(422, "REPORT_INVALID"),
        UPDATE(200, null),
        UPDATE_STALE(409, "VERSION_CONFLICT"),
        UPDATE_UNREADABLE_TEMPLATE(422, "REPORT_INVALID"),
        UPDATE_TO_NOTHING(200, null),
        UPDATE_UNKNOWN_FIELD(422, "REPORT_INVALID"),
        READ_TEMPLATE(200, null),
        PUBLISH(200, null),
        PUBLISH_STALE(409, "VERSION_CONFLICT");

        final int status;
        final String code;

        Outlet(int status, String code) {
            this.status = status;
            this.code = code;
        }

        HttpRequest.Builder request(ReportAccessIT test, Dataset dataset, long report) {
            Map<String, Object> unknownField = template(new Dataset(dataset.id(), MISSING, dataset.amount(),
                    dataset.day()));
            return switch (this) {
                case CREATE -> test.create(uniqueName(), template(dataset));
                case CREATE_UNUSED_SOURCE -> test.create(uniqueName(), template(dataset.id(), List.of(), List.of()));
                case CREATE_UNKNOWN_FIELD -> test.create(uniqueName(), unknownField);
                case CREATE_NUL_IN_FILTER -> test.create(uniqueName(), template(dataset, "a\u0000"));
                case UPDATE -> test.update(report, uniqueName(), template(dataset), 0);
                case UPDATE_STALE -> test.update(report, uniqueName(), template(dataset), 7);
                case UPDATE_UNREADABLE_TEMPLATE -> test.update(report, uniqueName(), Map.of(), 0);
                case UPDATE_TO_NOTHING -> test.update(report, uniqueName(), Map.of("templateVersion", 1, "rowCount", 1,
                        "columnCount", 1, "sources", List.of(), "cells", List.of()), 0);
                case UPDATE_UNKNOWN_FIELD -> test.update(report, uniqueName(), unknownField, 0);
                case READ_TEMPLATE -> test.getTemplate(report);
                case PUBLISH -> test.publishReport(report, 0);
                case PUBLISH_STALE -> test.publishReport(report, 7);
            };
        }
    }

    private void assertNotGranted(ApiClient client, HttpRequest.Builder request) throws Exception {
        JsonNode error = assertRefused(client, request, 403, "DATASOURCE_NOT_GRANTED");
        assertThat(error.has("details")).isFalse();
        assertThat(error.toString()).doesNotContain(PREFIX);
    }

    private static void assertAnswer(Outlet outlet, HttpResponse<String> response) {
        if (outlet.code == null) {
            json(response, outlet.status);
        } else {
            assertError(response, outlet.status, outlet.code);
        }
    }

    /** Every change counts from the next request of the same session on. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void anEditorNeedsAGrantEvenForTheirOwn(Outlet outlet, CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long editorId = insertUser(Role.EDITOR);
        long report = createReport(dataset, editorId);
        // A grant for another datasource and somebody else's grant for this one do not help.
        insertGrant(insertDatasource("GRANTED"), editorId);
        insertGrant(datasource, insertUser(Role.EDITOR));
        ApiClient editor = loginAs(editorId);

        assertNotGranted(editor, outlet.request(this, dataset, report));
        assertThat(output.getAll()).containsOnlyOnce("datasource.access_denied datasourceId=" + datasource + " entry=-");
        // Being published opens the result, not the template.
        publish(report);
        assertNotGranted(editor, outlet.request(this, dataset, report));

        insertGrant(datasource, editorId);
        assertAnswer(outlet, editor.send(outlet.request(this, dataset, report)));

        revokeGrants(editorId);
        report = createReport(dataset, editorId);
        assertNotGranted(editor, outlet.request(this, dataset, report));

        jdbc.sql("UPDATE datasource SET access_mode = 'ALL_EDITORS' WHERE id = ?").param(datasource).update();
        assertAnswer(outlet, editor.send(outlet.request(this, dataset, report)));
    }

    @ParameterizedTest
    @EnumSource(Outlet.class)
    void anAdministratorNeedsNone(Outlet outlet) throws Exception {
        Dataset dataset = insertDataset(insertDatasource("GRANTED"));
        long report = createReport(dataset, insertUser(Role.EDITOR));

        assertAnswer(outlet, admin.send(outlet.request(this, dataset, report)));
    }

    /** A viewer with a grant, also when they own the report; and a grant is no right to somebody else's report. */
    @ParameterizedTest
    @EnumSource(Outlet.class)
    void aGrantReplacesNeitherTheRoleNorTheOwner(Outlet outlet) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long viewerId = insertUser(Role.VIEWER);
        insertGrant(datasource, viewerId);
        assertRefused(loginAs(viewerId), outlet.request(this, dataset, createReport(dataset, viewerId)), 403,
                "FORBIDDEN");

        if (!outlet.name().startsWith("CREATE")) {
            long editorId = insertUser(Role.EDITOR);
            insertGrant(datasource, editorId);
            ApiClient editor = loginAs(editorId);
            long report = createReport(dataset, adminId);
            assertRefused(editor, outlet.request(this, dataset, report), 403, "REPORT_NOT_PUBLISHED");
            publish(report);
            assertRefused(editor, outlet.request(this, dataset, report), 403, "FORBIDDEN");
        }
    }

    /** Whichever of the two is missing. The version is told in between, as in openapi {@code updateReport}. */
    @Test
    void movingAReportNeedsBothDatasets(CapturedOutput output) throws Exception {
        long oldSource = insertDatasource("GRANTED");
        long newSource = insertDatasource("GRANTED");
        Dataset oldDataset = insertDataset(oldSource);
        Dataset newDataset = insertDataset(newSource);
        long editorId = insertUser(Role.EDITOR);
        long report = createReport(oldDataset, editorId);
        ApiClient editor = loginAs(editorId);
        HttpRequest.Builder move = update(report, uniqueName(), template(newDataset), 0);
        HttpRequest.Builder staleMove = update(report, uniqueName(), template(newDataset), 7);
        String denied = "datasource.access_denied datasourceId=";

        insertGrant(newSource, editorId);
        assertNotGranted(editor, move);
        assertNotGranted(editor, staleMove);
        assertThat(output.getAll()).contains(denied + oldSource + " ").doesNotContain(denied + newSource + " ");

        revokeGrants(editorId);
        insertGrant(oldSource, editorId);
        assertNotGranted(editor, move);
        assertThat(output.getAll()).contains(denied + newSource + " ");
        assertRefused(editor, staleMove, 409, "VERSION_CONFLICT");

        insertGrant(newSource, editorId);
        json(editor.send(move), 200);
        assertThat(datasetsOf(report)).containsExactly(newDataset.id());
    }

    /** Steps 1 to 3 know no field, so they read the same with and without a grant. */
    @Test
    void whatIsWrongBeforeAnyDatasetIsReadIsToldWithoutAGrant() throws Exception {
        Dataset dataset = insertDataset(insertDatasource("GRANTED"));
        ApiClient editor = loginAs(insertUser(Role.EDITOR));

        assertRefused(editor, create(uniqueName(), with(template(dataset), "page", Map.of("paper", "B5"))),
                422, "REPORT_INVALID");
        assertNotGranted(editor, create(uniqueName(), with(template(dataset), "page", Map.of())));
        assertRefused(editor, create(uniqueName(), with(template(dataset), "rowCount", 999)), 422, "REPORT_TOO_LARGE");
        assertRefused(editor, create(uniqueName(), template(MISSING, List.of(), List.of())), 422, "REPORT_INVALID");
    }

    /**
     * CR-008 §7.2: publishing checks EVERY dataset in {@code report_dataset} (e.g., source dataset + parameter
     * optionSource dataset) in ascending order; missing any one grant refuses with 403 {@code DATASOURCE_NOT_GRANTED}.
     */
    @Test
    void publishingChecksEveryInvolvedDatasetInReportDataset(CapturedOutput output) throws Exception {
        long ds1 = insertDatasource("GRANTED");
        long ds2 = insertDatasource("GRANTED");
        Dataset dataset1 = insertDataset(ds1);
        Dataset dataset2 = insertDataset(ds2);
        long editorId = insertUser(Role.EDITOR);
        long report = createReport(dataset1, editorId);
        jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)").params(report, dataset2.id())
                .update();
        ApiClient editor = loginAs(editorId);

        // Granted on dataset1 only -> refused on dataset2 (even with stale version).
        insertGrant(ds1, editorId);
        assertNotGranted(editor, publishReport(report, 0));
        assertNotGranted(editor, publishReport(report, 99));
        assertThat(output.getAll()).contains("datasource.access_denied datasourceId=" + ds2 + " entry=-");

        // Granted on dataset2 only -> refused on dataset1.
        revokeGrants(editorId);
        insertGrant(ds2, editorId);
        assertNotGranted(editor, publishReport(report, 0));
        assertThat(output.getAll()).contains("datasource.access_denied datasourceId=" + ds1 + " entry=-");

        // Granted on both -> succeeds.
        insertGrant(ds1, editorId);
        JsonNode published = json(editor.send(publishReport(report, 0)), 200);
        assertThat(published.get("visibility").asString()).isEqualTo("ALL_USERS");
        assertThat(published.get("version").asLong()).isOne();
    }

    /** CR-008 §7.2: the owner whose grant was revoked still sees that the report exists, can unpublish it, and delete it. */
    @Test
    void anOwnerWithoutAGrantSeesTheNameUnpublishesAndDeletes(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long editorId = insertUser(Role.EDITOR);
        String name = uniqueName();
        long report = createReport(name, dataset, editorId);
        publish(report);
        ApiClient editor = loginAs(editorId);

        HttpResponse<String> detail = editor.send(get(report));
        assertThat(json(detail, 200).get("name").asString()).isEqualTo(name);
        HttpResponse<String> list = editor.send(request("/api/reports?q=" + name).GET());
        assertThat(ids(json(list, 200))).containsExactly(report);
        for (HttpResponse<String> response : List.of(detail, list)) {
            assertThat(response.body()).doesNotContain("secret", "template", "sources", "dataset", "field");
        }
        // Unpublish needs no grant: narrows visibility from ALL_USERS -> UNPUBLISHED (version 0 -> 1).
        JsonNode unpublished = json(editor.send(unpublishReport(report, 0)), 200);
        assertThat(unpublished.get("visibility").asString()).isEqualTo("UNPUBLISHED");
        assertThat(unpublished.get("version").asLong()).isOne();
        // Unpublishing an already unpublished report still needs no grant (version 1 -> 2).
        JsonNode reunpublished = json(editor.send(unpublishReport(report, 1)), 200);
        assertThat(reunpublished.get("visibility").asString()).isEqualTo("UNPUBLISHED");
        assertThat(reunpublished.get("version").asLong()).isEqualTo(2);

        assertThat(editor.send(delete(report)).statusCode()).isEqualTo(204);
        assertThat(output.getAll()).doesNotContain("datasource.access_denied datasourceId=" + datasource + " ");
    }

    /**
     * Only ADMIN may send {@code datasourceId} on {@code GET /api/reports} (US-95, CR-008 §7.2); an invalid value
     * fails with 400 before the role check.
     */
    @ParameterizedTest
    @EnumSource(value = Role.class, names = {"EDITOR", "VIEWER"})
    void onlyAnAdminMayFilterByDatasource(Role role) throws Exception {
        long datasource = insertDatasource("GRANTED");
        long userId = insertUser(role);
        insertGrant(datasource, userId);
        ApiClient client = loginAs(userId);

        assertRefused(client, request("/api/reports?datasourceId=" + datasource).GET(), 403, "FORBIDDEN");
        assertRefused(client, request("/api/reports?datasourceId=" + MISSING).GET(), 403, "FORBIDDEN");

        for (ApiClient any : List.of(client, admin)) {
            for (String invalid : List.of("0", "-1")) {
                JsonNode err = assertRefused(any, request("/api/reports?datasourceId=" + invalid).GET(),
                        400, "VALIDATION_FAILED");
                assertThat(err.at("/fieldErrors/0/field").asString()).isEqualTo("datasourceId");
            }
            assertRefused(any, request("/api/reports?datasourceId=abc").GET(), 400, "BAD_REQUEST");
        }
        assertRefused(new ApiClient(port), request("/api/reports?datasourceId=" + datasource).GET(),
                401, "UNAUTHENTICATED");

        assertThat(json(admin.send(request("/api/reports?datasourceId=" + datasource).GET()), 200).has("items"))
                .isTrue();
    }

    /**
     * CR-008 §7.2 required counter-example: source dataset IS granted, while a parameter {@code optionSource} points
     * to an ungranted datasource. Create, update, preview, publish, unpublished render and unpublished parameter-values
     * must ALL refuse with 403 {@code DATASOURCE_NOT_GRANTED}.
     */
    @Test
    void sourceGrantedButOptionSourceNotGrantedIsRefusedAcrossAllOutlets(CapturedOutput output) throws Exception {
        long grantedDs = insertDatasource("GRANTED");
        long restrictedDs = insertDatasource("GRANTED");
        Dataset sourceDataset = insertDataset(grantedDs);
        Dataset optionDataset = insertDataset(restrictedDs);
        long editorId = insertUser(Role.EDITOR);
        insertGrant(grantedDs, editorId);
        ApiClient editor = loginAs(editorId);

        Map<String, Object> withRestrictedOption = Map.of(
                "templateVersion", 1,
                "rowCount", 1,
                "columnCount", 1,
                "parameters", List.of(Map.of(
                        "id", "p-city",
                        "name", "城市",
                        "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", optionDataset.id(), "fieldId", optionDataset.city()))),
                "sources", List.of(Map.of("id", "s1", "name", "订单", "datasetId", sourceDataset.id())),
                "cells", List.of());

        // 1. Create & Preview refused before step 4
        assertNotGranted(editor, create(uniqueName(), withRestrictedOption));
        assertNotGranted(editor, request("/api/reports/preview").POST(body(Map.of("template", withRestrictedOption))));

        // 2. Update from a granted-only report to one referencing the restricted optionSource -> refused
        long grantedReport = createReport(sourceDataset, editorId);
        assertNotGranted(editor, update(grantedReport, uniqueName(), withRestrictedOption, 0));

        // 3. Admin creates the report and hands it to the editor: publish, unpublished render, unpublished values -> refused
        long paramReport = json(admin.send(create(uniqueName(), withRestrictedOption)), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(editorId, paramReport).update();
        assertThat(datasetsOf(paramReport)).containsExactlyInAnyOrder(sourceDataset.id(), optionDataset.id());

        assertNotGranted(editor, publishReport(paramReport, 0));
        assertNotGranted(editor, request("/api/reports/" + paramReport + "/render").POST(body(Map.of())));
        assertNotGranted(editor, request("/api/reports/" + paramReport + "/parameters/p-city/values").GET());
        assertThat(output.getAll()).contains("datasource.access_denied datasourceId=" + restrictedDs + " ");

        // Once granted on restrictedDs too, create/update/publish all succeed.
        insertGrant(restrictedDs, editorId);
        json(editor.send(create(uniqueName(), withRestrictedOption)), 201);
        json(editor.send(publishReport(paramReport, 0)), 200);
    }

    /**
     * ADMIN {@code GET /api/reports?datasourceId=} matches reports referencing the datasource via either sources or
     * parameter {@code optionSource}, includes unpublished reports, deduplicates, combines with {@code q}, and returns
     * an empty page for a missing datasource (CR-008 §7.2).
     */
    @Test
    void adminFiltersReportsByDatasourceIncludingSourcesOptionSourcesAndUnpublished() throws Exception {
        String tag = uniqueName();
        long dsA = insertDatasource("GRANTED");
        long dsB = insertDatasource("GRANTED");
        long dsC = insertDatasource("GRANTED");
        Dataset datasetA = insertDataset(dsA);
        Dataset datasetB = insertDataset(dsB);
        Dataset datasetC = insertDataset(dsC);
        long editorId = insertUser(Role.EDITOR);

        // r1: unpublished, source on dsA only
        long r1 = createReport(tag + "r1", datasetA, editorId);
        // r2: published, source on dsB, parameter optionSource on dsA
        Map<String, Object> r2Tpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of("id", "p1", "name", "城市", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", datasetA.id(), "fieldId", datasetA.city()))),
                "sources", List.of(Map.of("id", "s1", "name", "s", "datasetId", datasetB.id())),
                "cells", List.of());
        long r2 = json(admin.send(create(tag + "r2", r2Tpl)), 201).get("id").asLong();
        publish(r2);
        // r3: unpublished, both source and parameter optionSource on dsA (must not duplicate!)
        Map<String, Object> r3Tpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(Map.of("id", "p1", "name", "城市", "type", "SINGLE_SELECT",
                        "optionSource", Map.of("datasetId", datasetA.id(), "fieldId", datasetA.city()))),
                "sources", List.of(Map.of("id", "s1", "name", "s", "datasetId", datasetA.id())),
                "cells", List.of());
        long r3 = json(admin.send(create(tag + "r3", r3Tpl)), 201).get("id").asLong();
        // r4: source on dsC only (unrelated)
        createReport(tag + "r4", datasetC, editorId);

        JsonNode onA = json(admin.send(request("/api/reports?datasourceId=" + dsA + "&q=" + tag).GET()), 200);
        assertThat(ids(onA)).containsExactlyInAnyOrder(r1, r2, r3);
        assertThat(onA.get("total").asLong()).isEqualTo(3);

        JsonNode onB = json(admin.send(request("/api/reports?datasourceId=" + dsB + "&q=" + tag).GET()), 200);
        assertThat(ids(onB)).containsExactly(r2);
        assertThat(onB.get("total").asLong()).isOne();

        // Missing datasource -> 200 empty page, never 404.
        JsonNode missing = json(admin.send(request("/api/reports?datasourceId=" + MISSING).GET()), 200);
        assertThat(missing.get("items")).isEmpty();
        assertThat(missing.get("total").asLong()).isZero();
    }

    /**
     * Checks the full validation & error order chain of {@code GET /api/reports/{id}/parameters/{parameterId}/values}
     * (openapi {@code listReportParameterValues}): 401 -> 400 format/q -> 404 REPORT -> 403 REPORT_NOT_PUBLISHED ->
     * 403 DATASOURCE_NOT_GRANTED (unpublished) -> 422 REPORT_INVALID (masked) -> 404 REPORT_PARAMETER ->
     * 400 VALIDATION_FAILED (unsupported type / no optionSource).
     */
    @Test
    void parameterValuesEndpointEnforcesOrderValidationVisibilityAndMasking() throws Exception {
        long ds = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(ds);
        long ownerId = insertUser(Role.EDITOR);
        ApiClient owner = loginAs(ownerId);
        ApiClient otherEditor = loginAs(insertUser(Role.EDITOR));
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));

        Map<String, Object> tpl = Map.of(
                "templateVersion", 1, "rowCount", 1, "columnCount", 1,
                "parameters", List.of(
                        Map.of("id", "p-city", "name", "城市", "type", "SINGLE_SELECT",
                                "optionSource", Map.of("datasetId", dataset.id(), "fieldId", dataset.city())),
                        Map.of("id", "p-month", "name", "月份", "type", "MONTH"),
                        Map.of("id", "p-free", "name", "自由", "type", "SINGLE_SELECT")),
                "sources", List.of(), "cells", List.of());
        long report = json(admin.send(create(uniqueName(), tpl)), 201).get("id").asLong();
        jdbc.sql("UPDATE report SET owner_id = ? WHERE id = ?").params(ownerId, report).update();

        // 401 unauthenticated
        assertRefused(new ApiClient(port), request("/api/reports/" + report + "/parameters/p-city/values").GET(),
                401, "UNAUTHENTICATED");

        // 400 invalid parameterId pattern or q > 64 chars (checked before 404 REPORT)
        assertRefused(viewer, request("/api/reports/" + MISSING + "/parameters/bad!id/values").GET(),
                400, "VALIDATION_FAILED");
        assertRefused(viewer, request("/api/reports/" + MISSING + "/parameters/p-city/values?q=" + "a".repeat(65)).GET(),
                400, "VALIDATION_FAILED");

        // 404 missing report
        JsonNode missingReport = assertRefused(viewer,
                request("/api/reports/" + MISSING + "/parameters/p-city/values").GET(), 404, "NOT_FOUND");
        assertThat(missingReport.at("/details/resourceType").asString()).isEqualTo("REPORT");

        // 403 REPORT_NOT_PUBLISHED for viewer & other editor on unpublished report
        assertRefused(viewer, request("/api/reports/" + report + "/parameters/p-city/values").GET(),
                403, "REPORT_NOT_PUBLISHED");
        assertRefused(otherEditor, request("/api/reports/" + report + "/parameters/p-city/values").GET(),
                403, "REPORT_NOT_PUBLISHED");

        // 403 DATASOURCE_NOT_GRANTED for owner without grant on unpublished report (before 404 REPORT_PARAMETER)
        assertNotGranted(owner, request("/api/reports/" + report + "/parameters/no-such-param/values").GET());

        // Publish -> viewer passes visibility and grant checks, hits 404 REPORT_PARAMETER and 400 TYPE_MISMATCH
        publish(report);
        JsonNode missingParam = assertRefused(viewer,
                request("/api/reports/" + report + "/parameters/no-such-param/values").GET(), 404, "NOT_FOUND");
        assertThat(missingParam.at("/details/resourceType").asString()).isEqualTo("REPORT_PARAMETER");

        for (String unsupported : List.of("p-month", "p-free")) {
            JsonNode err = assertRefused(viewer,
                    request("/api/reports/" + report + "/parameters/" + unsupported + "/values").GET(),
                    400, "VALIDATION_FAILED");
            assertThat(err.at("/fieldErrors/0/field").asString()).isEqualTo("parameterId");
            assertThat(err.at("/fieldErrors/0/code").asString()).isEqualTo("TYPE_MISMATCH");
        }

        // Break the stored template (missing field): ADMIN gets details, VIEWER and ungranted owner get masked 422.
        jdbc.sql("UPDATE report SET template = jsonb_set(template, '{parameters,0,optionSource,fieldId}', '999999') "
                + "WHERE id = ?").param(report).update();
        JsonNode adminInvalid = assertRefused(admin,
                request("/api/reports/" + report + "/parameters/p-city/values").GET(), 422, "REPORT_INVALID");
        assertThat(adminInvalid.at("/details/problems/0/reason").asString()).isEqualTo("FIELD_NOT_FOUND");

        for (ApiClient masked : List.of(viewer, owner)) {
            JsonNode err = assertRefused(masked,
                    request("/api/reports/" + report + "/parameters/p-city/values").GET(), 422, "REPORT_INVALID");
            assertThat(err.get("message").asString()).isEqualTo("报表需要所有者处理");
            assertThat(err.has("details")).isFalse();
        }
    }
}
