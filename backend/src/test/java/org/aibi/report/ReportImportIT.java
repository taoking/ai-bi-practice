package org.aibi.report;

import static org.aibi.report.imports.ExcelFiles.FRAMED;
import static org.aibi.report.imports.ExcelFiles.export;
import static org.aibi.report.imports.ExcelFiles.framed;
import static org.aibi.report.imports.ExcelFiles.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.aibi.common.security.Role;
import org.aibi.export.ExcelReader;
import org.aibi.export.ReadLimits;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularMerge;
import org.aibi.report.imports.ExcelFiles;
import org.aibi.support.ApiClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import tools.jackson.databind.JsonNode;

/** {@code POST /api/reports/template-import} (PRD US-96, 架构 §2.15.16), and saving what it returns. */
@ExtendWith(OutputCaptureExtension.class)
class ReportImportIT extends ReportHttp {

    private static final String PATH = "/api/reports/template-import";
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;
    private static final int MAX_TEMPLATE_BYTES = 512 * 1024;
    private static final int NEAR_LIMIT_BYTES = 400 * 1024;
    private static final long WAIT_SECONDS = 60;

    /** The real one; a few tests make it wait or fail. */
    @MockitoSpyBean
    ExcelReader reader;

    private HttpRequest.Builder upload(BodyPublisher file) {
        return new ApiClient(port).request(PATH).header("Content-Type", ReportController.XLSX).POST(file);
    }

    private HttpRequest.Builder upload(byte[] file) {
        return upload(BodyPublishers.ofByteArray(file));
    }

    private JsonNode imported(ApiClient client, byte[] file) throws Exception {
        return json(client.send(upload(file)), 200);
    }

    /** As the design page does for an empty report. */
    private static Map<String, Object> templateOf(JsonNode imported) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("templateVersion", 1);
        template.put("rowCount", imported.get("rowCount"));
        template.put("columnCount", imported.get("columnCount"));
        if (!imported.get("columnWidths").isEmpty()) {
            template.put("columnWidths", imported.get("columnWidths"));
        }
        template.put("sources", List.of());
        template.put("cells", imported.get("cells"));
        return template;
    }

    /** @return the template as it is stored */
    private JsonNode save(JsonNode imported) throws Exception {
        long report = json(admin.send(create(uniqueName(), templateOf(imported))), 201).get("id").asLong();
        return json(admin.send(getTemplate(report)), 200).get("template");
    }

    /** Counted here on its own: nothing of the normal form is missing in what is returned. */
    private static int bytes(JsonNode imported) {
        return JSON.writeValueAsBytes(templateOf(imported)).length;
    }

    // ---- what comes back ----------------------------------------------------------------------------

    @Test
    void whatIsImportedCanBeSavedAsItIs(CapturedOutput output) throws Exception {
        byte[] ours = export(List.of(new TabularCell(1, 1, "secret-title", FRAMED), text(3, 1, "secret-text"),
                new TabularCell(3, 2, null, FRAMED)), List.of(TabularMerge.ofSpan(1, 1, 2, 3)));
        State before = state();

        for (byte[] file : List.of(ours, ExcelFiles.libreOffice())) {
            JsonNode imported = imported(admin, file);

            assertThat(state()).isEqualTo(before);
            assertThat(imported.propertyNames()).containsExactlyInAnyOrder("rowCount", "columnCount", "columnWidths",
                    "cells", "notices");
            JsonNode title = imported.at("/cells/0");
            assertThat(List.of(title.get("rowSpan").asInt(), title.get("columnSpan").asInt())).containsExactly(2, 3);
            assertThat(title.at("/style/backgroundColor").asString()).startsWith("#");
            assertThat(title.at("/style/borders").propertyNames())
                    .containsExactlyInAnyOrder("top", "right", "bottom", "left");

            JsonNode stored = save(imported);
            assertThat(stored.get("cells")).isEqualTo(imported.get("cells"));
            assertThat(stored.get("rowCount")).isEqualTo(imported.get("rowCount"));
            assertThat(stored.get("columnCount")).isEqualTo(imported.get("columnCount"));
            before = state();
        }

        List<String> lines = importLines(output);
        assertThat(lines).hasSize(2);
        assertThat(lines.getFirst()).containsPattern("report\\.template_imported fileBytes=" + ours.length
                + " rows=3 columns=3 cells=3 durationMs=\\d+\"");
        assertThat(output.getAll()).doesNotContain("secret-title", "secret-text", "secret-sheet", "销售月报");
    }

    @Test
    void noticesHaveACountOnlyWhereTheContractSaysSo() throws Exception {
        JsonNode notices = imported(admin, ExcelFiles.libreOffice()).get("notices");

        assertThat(notices.get(0)).isEqualTo(JSON.readTree("""
                {"code": "FORMULAS", "count": 1, "message": "1 个公式没有导入，格子留空"}"""));
        JsonNode near = imported(admin, filledUpTo(NEAR_LIMIT_BYTES + 1).file()).at("/notices/0");
        assertThat(near.propertyNames()).containsExactlyInAnyOrder("code", "message");
    }

    private static List<String> importLines(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains("report.template_import")).toList();
    }

    // ---- size ---------------------------------------------------------------------------------------

    private record Filled(int cells, int textLength) {

        byte[] file() {
            return framed(cells, "t".repeat(textLength));
        }
    }

    /** As many cells with everything as fit, and text to make it exactly that many bytes. */
    private Filled filledUpTo(int target) throws Exception {
        int cells = 1000;
        int bytes = bytes(imported(admin, framed(cells, "")));
        int perCell = bytes / cells;
        cells += (target - bytes) / perCell - 1;
        int missing = target - bytes(imported(admin, framed(cells, "")));
        assertThat(missing).isBetween(1, 1000);
        return new Filled(cells, missing);
    }

    /** What is imported can always be saved: the limit is the same to the byte. */
    @Test
    void theLargestTemplateIsImportedAndSavedAndNothingLarger(CapturedOutput output) throws Exception {
        Filled largest = filledUpTo(MAX_TEMPLATE_BYTES);
        JsonNode imported = imported(admin, largest.file());
        assertThat(bytes(imported)).isEqualTo(MAX_TEMPLATE_BYTES);
        assertThat(imported.get("cells")).hasSize(largest.cells());
        assertThat(imported.at("/notices/0/message").asString())
                .isEqualTo("模板已有 512 KB。绑定数据、加条件后会继续变大，最多 512 KB");
        save(imported);

        for (Filled larger : List.of(new Filled(largest.cells(), largest.textLength() + 1),
                new Filled(largest.cells() + 1, largest.textLength()))) {
            JsonNode refused = assertRefused(admin, upload(larger.file()), 422, "REPORT_TOO_LARGE");
            assertThat(refused.get("message").asString())
                    .isEqualTo("表样太大，转成报表模板后最多 512 KB。请减少格子、边框等样式或文字后再上传");
            assertThat(refused.get("details")).isEqualTo(JSON.readTree("""
                    {"limit": "TEMPLATE_BYTES", "max": 524288}"""));
        }
        assertThat(importLines(output).getLast()).contains("report.template_import_refused reason=TEMPLATE_BYTES ");
    }

    @Test
    void moreThan400KbIsImportedWithANotice() throws Exception {
        Filled near = filledUpTo(NEAR_LIMIT_BYTES);

        assertThat(imported(admin, near.file()).get("notices")).isEmpty();
        assertThat(imported(admin, new Filled(near.cells(), near.textLength() + 1).file()).get("notices"))
                .isEqualTo(JSON.readTree("""
                        [{"code": "SIZE_NEAR_LIMIT", "message": "模板已有 400 KB。绑定数据、加条件后会继续变大，最多 512 KB"}]"""));
    }

    // ---- who, and which requests ----------------------------------------------------------------------

    @Test
    void onlyEditorsAndAdministratorsAndNothingIsReadBefore() throws Exception {
        byte[] file = export(text(1, 1, "secret-text"));
        ApiClient viewer = loginAs(insertUser(Role.VIEWER));
        insertDatasource("GRANTED");
        ApiClient editorWithoutGrants = loginAs(insertUser(Role.EDITOR));

        assertRefused(new ApiClient(port).withCsrf(), upload(file), 401, "UNAUTHENTICATED");
        assertRefused(viewer, upload(file), 403, "FORBIDDEN");
        assertError(admin.sendRaw(upload(file)), 403, "CSRF_INVALID");
        verify(reader, never()).read(any(), any());

        assertThat(imported(editorWithoutGrants, file).at("/cells/0/content/text").asString()).isEqualTo("secret-text");
    }

    @Test
    void onlyExcelFilesOfAtMostOneMegabyte() throws Exception {
        byte[] file = export(text(1, 1, "a"));
        for (byte[] body : List.of(file, new byte[0])) {
            JsonNode refused = assertRefused(admin, request(PATH).POST(BodyPublishers.ofByteArray(body)), 415,
                    "UNSUPPORTED_MEDIA_TYPE");
            assertThat(refused.get("message").asString()).isEqualTo("不支持请求的 Content-Type");
        }
        assertRefused(admin, new ApiClient(port).request(PATH).POST(BodyPublishers.ofByteArray(file)), 415,
                "UNSUPPORTED_MEDIA_TYPE");
        byte[] tooLarge = new byte[MAX_REQUEST_BYTES + 1];
        assertRefused(admin, upload(tooLarge), 413, "PAYLOAD_TOO_LARGE");
        // without a declared length
        assertRefused(admin, upload(BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(tooLarge))), 413,
                "PAYLOAD_TOO_LARGE");
        verify(reader, never()).read(any(), any());

        // read, and then refused for what is in it
        for (byte[] body : List.of(new byte[0], new byte[MAX_REQUEST_BYTES])) {
            JsonNode refused = assertRefused(admin, upload(body), 422, "REPORT_IMPORT_INVALID");
            assertThat(refused.get("details")).isEqualTo(JSON.readTree("{\"reason\": \"NOT_XLSX\"}"));
        }
    }

    @Test
    void aRefusalSaysWhereButNotWhat(CapturedOutput output) throws Exception {
        JsonNode cell = assertRefused(admin, upload(export(text(3, 2, "secret".repeat(200)))), 422,
                "REPORT_IMPORT_INVALID");
        assertThat(cell.get("details")).isEqualTo(JSON.readTree("""
                {"reason": "CELL_TEXT_TOO_LONG", "row": 3, "column": 2}"""));
        JsonNode rows = assertRefused(admin, upload(export(text(201, 1, "secret"))), 422, "REPORT_TOO_LARGE");
        assertThat(rows.get("details")).isEqualTo(JSON.readTree("""
                {"limit": "TEMPLATE_ROWS", "max": 200, "row": 201, "column": 1}"""));

        assertThat(cell.toString() + rows + output.getAll()).doesNotContain("secret");
        assertThat(importLines(output)).hasSize(2);
        assertThat(importLines(output).getFirst()).containsPattern(
                "report\\.template_import_refused reason=CELL_TEXT_TOO_LONG fileBytes=\\d+ durationMs=\\d+\"");
        assertThat(importLines(output).getLast()).contains("reason=TEMPLATE_ROWS ");
    }

    // ---- at the same time ---------------------------------------------------------------------------

    /** Two are being read, held by the test and not by their size; nothing here depends on how fast anything is. */
    @Test
    void whileTwoAreReadTheThirdIsRefusedAndEverythingElseWorks(CapturedOutput output) throws Exception {
        byte[] file = export(text(1, 1, "a"));
        byte[] hostile = ExcelFiles.slow();
        CountDownLatch reading = new CountDownLatch(2);
        CountDownLatch mayGoOn = new CountDownLatch(1);
        doAnswer(read -> {
            reading.countDown();
            assertThat(mayGoOn.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            return read.callRealMethod();
        }).when(reader).read(any(), any());

        List<CompletableFuture<JsonNode>> uploads = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                ApiClient editor = loginAs(insertUser(Role.EDITOR));
                uploads.add(CompletableFuture.supplyAsync(() -> refusedAsHostile(editor, hostile)));
            }
            assertThat(reading.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            JsonNode busy = assertRefused(admin, upload(file), 503, "IMPORT_BUSY");
            assertThat(busy.get("message").asString()).isEqualTo("正在处理的文件太多，请稍后再试");
            assertThat(importLines(output)).isEmpty();
            json(admin.send(request("/api/reports").GET()), 200);
            json(admin.send(request("/api/reports/preview").POST(body(Map.of("template", Map.of("templateVersion", 1,
                    "rowCount", 1, "columnCount", 1, "sources", List.of(), "cells", List.of(Map.of("id", "a", "row", 1,
                            "column", 1, "content", Map.of("type", "TEXT", "text", "a")))))))), 200);
        } finally {
            mayGoOn.countDown();
        }
        for (CompletableFuture<JsonNode> upload : uploads) {
            assertThat(upload.get(WAIT_SECONDS, TimeUnit.SECONDS).at("/details/reason").asString())
                    .isIn("TOO_COMPLEX", "NO_CONTENT");
        }
        imported(admin, file);
    }

    private JsonNode refusedAsHostile(ApiClient client, byte[] file) {
        try {
            return assertError(client.send(upload(file)), 422, "REPORT_IMPORT_INVALID");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** More often than there are slots. */
    @Test
    void theSlotComesBackAfterEveryKindOfFailure(CapturedOutput output) throws Exception {
        byte[] file = export(text(1, 1, "a"));
        for (int i = 0; i < 3; i++) {
            assertRefused(admin, upload(Arrays.copyOf(file, file.length / 2)), 422, "REPORT_IMPORT_INVALID");
            assertRefused(admin, upload(export(text(1, 51, "a"))), 422, "REPORT_TOO_LARGE");
        }

        doAnswer(read -> {
            ReadLimits limits = read.getArgument(1);
            assertThat(limits.timeout()).isEqualTo(Duration.ofSeconds(5));
            return new ExcelReader().read(read.getArgument(0), new ReadLimits(limits.rows(), limits.columns(),
                    limits.cells(), limits.merges(), limits.cellTextCodePoints(), limits.totalTextLength(),
                    Duration.ofNanos(1)));
        }).when(reader).read(any(), any());
        for (int i = 0; i < 3; i++) {
            JsonNode refused = assertRefused(admin, upload(file), 422, "REPORT_IMPORT_INVALID");
            assertThat(refused.get("message").asString()).isEqualTo("文件太复杂，处理超时，请简化后再上传");
            assertThat(refused.get("details")).isEqualTo(JSON.readTree("{\"reason\": \"TOO_COMPLEX\"}"));
        }
        assertThat(importLines(output).getLast()).contains("reason=TOO_COMPLEX ");

        for (Throwable failure : List.of(new IllegalStateException("test"), new OutOfMemoryError("test"))) {
            doThrow(failure).when(reader).read(any(), any());
            for (int i = 0; i < 3; i++) {
                assertRefused(admin, upload(file), 500, "INTERNAL_ERROR");
            }
        }

        doAnswer(read -> read.callRealMethod()).when(reader).read(any(), any());
        imported(admin, file);
    }

    /** More than there are slots, each with half of its file sent and the server waiting for the rest. */
    @Test
    void slowUploadsHoldNoSlot() throws Exception {
        byte[] file = export(text(1, 1, "a"));
        int half = file.length / 2;
        List<Socket> uploads = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                Socket upload = new Socket("localhost", port);
                uploads.add(upload);
                upload.setSoTimeout((int) Duration.ofSeconds(WAIT_SECONDS).toMillis());
                upload.getOutputStream().write(("POST " + PATH + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                        + "Content-Type: " + ReportController.XLSX + "\r\nContent-Length: " + file.length + "\r\n"
                        + "Cookie: BI_SESSION=" + admin.cookie("BI_SESSION").orElseThrow() + "; "
                        + ApiClient.CSRF_COOKIE + "=" + admin.cookie(ApiClient.CSRF_COOKIE).orElseThrow() + "\r\n"
                        + ApiClient.CSRF_HEADER + ": " + admin.cookie(ApiClient.CSRF_COOKIE).orElseThrow()
                        + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                upload.getOutputStream().write(file, 0, half);
                upload.getOutputStream().flush();
            }
            awaitThreadsReadingABody(3);

            imported(admin, file);
            imported(loginAs(insertUser(Role.EDITOR)), file);

            awaitThreadsReadingABody(3);
            for (Socket upload : uploads) {
                upload.getOutputStream().write(file, half, file.length - half);
                upload.getOutputStream().flush();
                assertThat(new String(upload.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                        .startsWith("HTTP/1.1 200").contains("\"rowCount\":1");
            }
        } finally {
            for (Socket upload : uploads) {
                upload.close();
            }
        }
    }

    /** The server runs in this process. */
    private static void awaitThreadsReadingABody(int expected) throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(WAIT_SECONDS);
        while (Thread.getAllStackTraces().values().stream().filter(stack -> Arrays.stream(stack)
                .anyMatch(frame -> frame.getClassName().endsWith("RequestSizeLimitFilter$LimitedInputStream")))
                .count() < expected) {
            assertThat(Instant.now()).as("uploads are being received").isBefore(deadline);
            Thread.sleep(10);
        }
    }
}
