package org.aibi.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.aibi.common.security.Role;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;

/** Audit rows of report writes (PRD US-93, openapi {@code AuditLog.details}); refused ones: {@link #assertRefused}. */
@ExtendWith(OutputCaptureExtension.class)
class ReportAuditIT extends ReportHttp {

    @Autowired
    PlatformTransactionManager transactionManager;

    private long editorId;
    private ApiClient editor;
    private Dataset dataset;
    private Dataset otherDataset;
    private String name;
    private long report;
    private long visibleUserId;
    private String visibleUsername;

    @BeforeEach
    void setUp() throws Exception {
        editorId = insertUser(Role.EDITOR);
        editor = loginAs(editorId);
        dataset = openDataset();
        otherDataset = openDataset();
        name = uniqueName();
        report = createReport(name, dataset, editorId);
        visibleUserId = insertUser(Role.VIEWER);
        visibleUsername = jdbc.sql("SELECT username FROM app_user WHERE id = ?").param(visibleUserId)
                .query(String.class).single();
    }

    /** Every report write, with the changed fields it must record; {@code null}: the key is not there. */
    enum Write {
        CREATE("REPORT_CREATED", null),
        UPDATE_NAME("REPORT_UPDATED", "[\"name\"]"),
        UPDATE_DESCRIPTION("REPORT_UPDATED", "[\"description\"]"),
        UPDATE_FILTER_VALUE("REPORT_UPDATED", "[\"template\"]"),
        MOVE("REPORT_UPDATED", "[\"template\"]"),
        /** Compared as stored: trimmed name, normal form of the template. */
        UPDATE_NOTHING("REPORT_UPDATED", "[]"),
        PUBLISH("REPORT_PUBLISHED", null),
        REPUBLISH("REPORT_PUBLISHED", null),
        UNPUBLISH("REPORT_UNPUBLISHED", null),
        REUNPUBLISH("REPORT_UNPUBLISHED", null),
        SAVE_VISIBILITY("REPORT_VISIBILITY_CHANGED", null),
        SAVE_SAME_VISIBILITY("REPORT_VISIBILITY_CHANGED", null),
        DELETE("REPORT_DELETED", null);

        final String action;
        final String changedFields;

        Write(String action, String changedFields) {
            this.action = action;
            this.changedFields = changedFields;
        }

        HttpRequest.Builder request(ReportAuditIT test) {
            Map<String, Object> template = template(test.dataset);
            return switch (this) {
                case CREATE -> test.create(test.name, template);
                case UPDATE_NAME -> test.update(test.report, test.name + "new", template, 0);
                case UPDATE_DESCRIPTION -> test.request("/api/reports/" + test.report).PUT(body(Map.of("name", test.name,
                        "description", "secret-description", "template", template, "version", 0)));
                case UPDATE_FILTER_VALUE ->
                        test.update(test.report, test.name, template(test.dataset, "secret-other"), 0);
                case MOVE -> test.update(test.report, test.name, template(test.otherDataset), 0);
                case UPDATE_NOTHING -> test.update(test.report, " " + test.name + " ", template, 0);
                case PUBLISH -> test.publishReport(test.report, 0);
                case REPUBLISH -> {
                    test.publish(test.report);
                    yield test.publishReport(test.report, 0);
                }
                case UNPUBLISH -> {
                    test.publish(test.report);
                    yield test.unpublishReport(test.report, 0);
                }
                case REUNPUBLISH -> test.unpublishReport(test.report, 0);
                case SAVE_VISIBILITY -> test.saveVisibility(test.report, ReportVisibility.SPECIFIC_USERS,
                        List.of(test.visibleUserId), 0);
                case SAVE_SAME_VISIBILITY ->
                        test.saveVisibility(test.report, ReportVisibility.UNPUBLISHED, List.of(), 0);
                case DELETE -> test.delete(test.report);
            };
        }

        JsonNode expectedDetails(ReportAuditIT test) {
            long datasetId = this == MOVE ? test.otherDataset.id() : test.dataset.id();
            return switch (this) {
                case PUBLISH -> JSON.readTree("{\"visibilityFrom\":\"UNPUBLISHED\",\"visibilityTo\":\"ALL_USERS\","
                        + "\"datasetIds\":[" + datasetId + "]}");
                case REPUBLISH -> JSON.readTree("{\"visibilityFrom\":\"ALL_USERS\",\"visibilityTo\":\"ALL_USERS\","
                        + "\"datasetIds\":[" + datasetId + "]}");
                case UNPUBLISH -> JSON.readTree(
                        "{\"visibilityFrom\":\"ALL_USERS\",\"visibilityTo\":\"UNPUBLISHED\"}");
                case REUNPUBLISH -> JSON.readTree(
                        "{\"visibilityFrom\":\"UNPUBLISHED\",\"visibilityTo\":\"UNPUBLISHED\"}");
                case SAVE_VISIBILITY -> JSON.valueToTree(Map.of("visibilityFrom", "UNPUBLISHED", "visibilityTo",
                        "SPECIFIC_USERS", "addedUsers", List.of(Map.of("id", (int) test.visibleUserId, "username",
                                test.visibleUsername)),
                        "removedUsers", List.of(), "addedCount", 1, "removedCount", 0));
                case SAVE_SAME_VISIBILITY -> JSON.valueToTree(Map.of("visibilityFrom", "UNPUBLISHED", "visibilityTo",
                        "UNPUBLISHED", "addedUsers", List.of(), "removedUsers", List.of(), "addedCount", 0,
                        "removedCount", 0));
                default -> JSON.readTree("{\"datasetIds\":[" + datasetId + "],\"cellCount\":2"
                        + (changedFields == null ? "" : ",\"changedFields\":" + changedFields) + "}");
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteLeavesOneRowWithoutAnythingOfTheTemplate(Write write, CapturedOutput output) throws Exception {
        HttpRequest.Builder req = write.request(this);
        long rowsBefore = state().auditRows();
        int logStart = output.getAll().length();

        HttpResponse<String> response = editor.send(req);

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        assertThat(state().auditRows()).isEqualTo(rowsBefore + 1);
        long target = write == Write.CREATE ? JSON.readTree(response.body()).get("id").asLong() : report;
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query().singleRow();
        assertThat(row).containsEntry("action", write.action).containsEntry("actor_id", editorId)
                .containsEntry("target_type", "REPORT").containsEntry("target_id", target)
                .containsEntry("target_name", write == Write.UPDATE_NAME ? name + "new" : name);
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(write.expectedDetails(this));
        assertThat(row.toString()).doesNotContain("secret");
        assertThat(output.getAll().substring(logStart)).doesNotContain("secret-");
    }

    /** Publish records all involved datasets in ascending order, or an empty list for an empty template. */
    @Test
    void publishAuditRecordsAllDatasetIdsAscendingAndEmptyListForEmptyTemplate() throws Exception {
        long minDs = Math.min(dataset.id(), otherDataset.id());
        long maxDs = Math.max(dataset.id(), otherDataset.id());
        jdbc.sql("INSERT INTO report_dataset (report_id, dataset_id) VALUES (?, ?)").params(report, otherDataset.id())
                .update();

        HttpResponse<String> multi = editor.send(publishReport(report, 0));
        assertThat(multi.statusCode()).isEqualTo(200);
        String multiDetails = jdbc.sql("SELECT details::text FROM audit_log WHERE request_id = ?")
                .param(multi.headers().firstValue("X-Request-Id").orElseThrow()).query(String.class).single();
        assertThat(JSON.readTree(multiDetails)).isEqualTo(JSON.readTree(
                "{\"visibilityFrom\":\"UNPUBLISHED\",\"visibilityTo\":\"ALL_USERS\",\"datasetIds\":["
                        + minDs + "," + maxDs + "]}"));

        long emptyId = json(editor.send(create(uniqueName(), Map.of("templateVersion", 1, "rowCount", 1,
                "columnCount", 1, "sources", List.of(), "cells", List.of()))), 201).get("id").asLong();
        HttpResponse<String> emptyPub = editor.send(publishReport(emptyId, 0));
        assertThat(emptyPub.statusCode()).isEqualTo(200);
        String emptyDetails = jdbc.sql("SELECT details::text FROM audit_log WHERE request_id = ?")
                .param(emptyPub.headers().firstValue("X-Request-Id").orElseThrow()).query(String.class).single();
        assertThat(JSON.readTree(emptyDetails)).isEqualTo(JSON.readTree(
                "{\"visibilityFrom\":\"UNPUBLISHED\",\"visibilityTo\":\"ALL_USERS\",\"datasetIds\":[]}"));
    }

    /** No change without its row: the audit row cannot be written, so nothing is. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aFailedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        HttpRequest.Builder req = write.request(this);
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'REPORT%') NOT VALID")
                .update();
        int logStart = output.getAll().length();

        assertRefused(editor, req, 500, "INTERNAL_ERROR");

        assertThat(output.getAll().substring(logStart)).doesNotContain("secret-", "report created id=",
                "report updated id=", "report published id=", "report unpublished id=", "report visibility changed id=",
                "report deleted id=");
    }

    /** Two deletes wait behind an uncommitted rename: one deletes and records the new name, the other finds nothing. */
    @Test
    void concurrentDeletesLeaveOneRowWithTheLastName() throws Exception {
        long rowsBefore = state().auditRows();
        try (ExecutorService requests = Executors.newFixedThreadPool(2)) {
            List<Future<HttpResponse<String>>> deletes = new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.sql("UPDATE report SET name = ?, version = version + 1 WHERE id = ?").params(name + "new", report)
                        .update();
                List<Future<HttpResponse<String>>> started = List.of(
                        requests.submit(() -> editor.send(delete(report))),
                        requests.submit(() -> editor.send(delete(report))));
                awaitLockWaiters(2);
                return started;
            });

            assertThat(List.of(deletes.get(0).get(30, TimeUnit.SECONDS).statusCode(),
                    deletes.get(1).get(30, TimeUnit.SECONDS).statusCode())).containsExactlyInAnyOrder(204, 404);
        }

        assertThat(state().auditRows()).isEqualTo(rowsBefore + 1);
        assertThat(jdbc.sql("SELECT target_name FROM audit_log WHERE action = 'REPORT_DELETED' AND target_id = ?")
                .param(report).query(String.class).list()).containsExactly(name + "new");
    }
}
