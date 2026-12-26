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
        READ_TEMPLATE(200, null);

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

        assertRefused(editor, create(uniqueName(), with(template(dataset), "page", Map.of())), 422, "REPORT_INVALID");
        assertRefused(editor, create(uniqueName(), with(template(dataset), "rowCount", 999)), 422, "REPORT_TOO_LARGE");
        assertRefused(editor, create(uniqueName(), template(MISSING, List.of(), List.of())), 422, "REPORT_INVALID");
    }

    /** CR-008 §7.2: the owner whose grant was revoked still sees that the report exists and can delete it. */
    @Test
    void anOwnerWithoutAGrantSeesTheNameAndDeletes(CapturedOutput output) throws Exception {
        long datasource = insertDatasource("GRANTED");
        Dataset dataset = insertDataset(datasource);
        long editorId = insertUser(Role.EDITOR);
        String name = uniqueName();
        long report = createReport(name, dataset, editorId);
        ApiClient editor = loginAs(editorId);

        HttpResponse<String> detail = editor.send(get(report));
        assertThat(json(detail, 200).get("name").asString()).isEqualTo(name);
        HttpResponse<String> list = editor.send(request("/api/reports?q=" + name).GET());
        assertThat(ids(json(list, 200))).containsExactly(report);
        for (HttpResponse<String> response : List.of(detail, list)) {
            assertThat(response.body()).doesNotContain("secret", "template", "sources", "dataset", "field");
        }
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
}
