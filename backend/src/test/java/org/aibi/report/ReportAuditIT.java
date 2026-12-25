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

    @BeforeEach
    void setUp() throws Exception {
        editorId = insertUser(Role.EDITOR);
        editor = loginAs(editorId);
        dataset = openDataset();
        otherDataset = openDataset();
        name = uniqueName();
        report = createReport(name, dataset, editorId);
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
                case DELETE -> test.delete(test.report);
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteLeavesOneRowWithoutAnythingOfTheTemplate(Write write, CapturedOutput output) throws Exception {
        long rowsBefore = state().auditRows();
        int logStart = output.getAll().length();

        HttpResponse<String> response = editor.send(write.request(this));

        assertThat(response.statusCode()).as(response.body()).isBetween(200, 204);
        assertThat(state().auditRows()).isEqualTo(rowsBefore + 1);
        long target = write == Write.CREATE ? JSON.readTree(response.body()).get("id").asLong() : report;
        Map<String, Object> row = jdbc.sql("SELECT * FROM audit_log WHERE request_id = ?")
                .param(response.headers().firstValue("X-Request-Id").orElseThrow()).query().singleRow();
        assertThat(row).containsEntry("action", write.action).containsEntry("actor_id", editorId)
                .containsEntry("target_type", "REPORT").containsEntry("target_id", target)
                .containsEntry("target_name", write == Write.UPDATE_NAME ? name + "new" : name);
        long datasetId = write == Write.MOVE ? otherDataset.id() : dataset.id();
        JsonNode expected = JSON.readTree("{\"datasetIds\":[" + datasetId + "],\"cellCount\":2"
                + (write.changedFields == null ? "" : ",\"changedFields\":" + write.changedFields) + "}");
        assertThat(JSON.readTree(row.get("details").toString())).isEqualTo(expected);
        assertThat(row.toString()).doesNotContain("secret");
        assertThat(output.getAll().substring(logStart)).doesNotContain("secret-");
    }

    /** No change without its row: the audit row cannot be written, so nothing is. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aFailedAuditInsertRollsTheWriteBack(Write write, CapturedOutput output) throws Exception {
        // NOT VALID: rows of earlier tests stay.
        jdbc.sql("ALTER TABLE audit_log ADD CONSTRAINT ck_test_reject CHECK (action NOT LIKE 'REPORT%') NOT VALID")
                .update();
        int logStart = output.getAll().length();

        assertRefused(editor, write.request(this), 500, "INTERNAL_ERROR");

        assertThat(output.getAll().substring(logStart)).doesNotContain("secret-", "report created id=",
                "report updated id=", "report deleted id=");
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
