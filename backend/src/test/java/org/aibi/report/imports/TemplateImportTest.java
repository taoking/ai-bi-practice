package org.aibi.report.imports;

import static org.aibi.report.imports.ExcelFiles.FRAMED;
import static org.aibi.report.imports.ExcelFiles.export;
import static org.aibi.report.imports.ExcelFiles.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.export.ExcelReader;
import org.aibi.export.ReadCell;
import org.aibi.export.ReadNotice;
import org.aibi.export.ReadSheet;
import org.aibi.export.SheetTooLargeException;
import org.aibi.export.SheetUnreadableException;
import org.aibi.export.TabularAlign;
import org.aibi.export.TabularBorder;
import org.aibi.export.TabularBorder.Line;
import org.aibi.export.TabularBorders;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.report.template.ReportTemplate.Border;
import org.aibi.report.template.ReportTemplate.BorderStyle;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.ColumnWidth;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/** Files to cells, with the real reader; saving what comes out is in {@code ReportImportIT}. */
class TemplateImportTest {

    private static final Pattern MESSAGE = Pattern.compile("“([^“”]+)” \\|$");
    private static Map<String, Map<String, Object>> schemas;

    private final TemplateImport templates = new TemplateImport(new ImportSlots(), new ExcelReader());

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadContract() throws IOException {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(20 * 1024 * 1024);
        try (Reader reader = Files.newBufferedReader(Path.of("..", "docs", "03-设计", "openapi.yaml"))) {
            Map<String, Map<String, Object>> root = new Yaml(options).load(reader);
            schemas = (Map<String, Map<String, Object>>) root.get("components").get("schemas");
        }
    }

    /** The message in the row of a table that starts with {@code start}. */
    private static String messageOfContract(String schema, String start) {
        List<String> rows = ((String) schemas.get(schema).get("description")).lines()
                .filter(line -> line.startsWith("| " + start)).toList();
        assertThat(rows).as("rows for %s", start).hasSize(1);
        Matcher message = MESSAGE.matcher(rows.getFirst());
        assertThat(message.find()).as(rows.getFirst()).isTrue();
        return message.group(1);
    }

    private static List<String> names(Enum<?>[] values) {
        return Stream.of(values).map(Enum::name).toList();
    }

    // ---- cells ------------------------------------------------------------------------------------

    @Test
    void aFileOfOurOwnExport() {
        ReportTemplateImport imported = templates.read(export(List.of(
                new TabularCell(1, 1, "Title", FRAMED),
                text(4, 2, "=1+1"),
                new TabularCell(4, 1, null, FRAMED),
                text(5, 5, null)), List.of(TabularMerge.ofSpan(1, 1, 2, 3))));

        assertThat(List.of(imported.rowCount(), imported.columnCount())).containsExactly(4, 3);
        assertThat(imported.notices()).isEmpty();
        Border line = new Border(BorderStyle.THIN, "#FF0000");
        // the export writes every alignment, also the default one
        CellStyle framed = new CellStyle(null, TextAlign.LEFT, true, null, null, "#123456", "#FFEE00",
                new Borders(line, line, line, line));
        // POI writes the default font with the color number 8
        CellStyle plain = new CellStyle(null, TextAlign.LEFT, null, null, null, "#000000", null, null);
        List<String> ids = imported.cells().stream().map(Cell::id).toList();
        assertThat(ids).doesNotHaveDuplicates().allMatch(id -> id.matches("[0-9a-f-]{36}"));
        // in the normal form: no spans of 1, no up parent, nothing that is the default
        assertThat(imported.cells()).containsExactly(
                new Cell(ids.get(0), 1, 1, 2, 3, null, Parent.AUTO, null, framed, new Text("Title")),
                new Cell(ids.get(1), 4, 1, null, null, null, Parent.AUTO, null, framed, new Text("")),
                new Cell(ids.get(2), 4, 2, null, null, null, Parent.AUTO, null, plain, new Text("=1+1")));
    }

    /** All values differ, so that none can be lost or end up as another one. */
    @Test
    void everySideAndEveryStyleKeepsItsPlace() {
        TabularBorders sides = new TabularBorders(new TabularBorder(Line.THIN, "#110000"),
                new TabularBorder(Line.MEDIUM, "#002200"), new TabularBorder(Line.THICK, "#000033"),
                new TabularBorder(Line.MEDIUM, "#444400"));
        TabularBorders onlyLeft = new TabularBorders(null, null, null, new TabularBorder(Line.THIN, "#550055"));

        List<Cell> cells = templates.read(export(
                new TabularCell(2, 2, "italic", new TabularCellStyle(DataType.STRING, null, null, TabularAlign.CENTER,
                        false, true, 14, "#123456", "#FFEE00", sides)),
                new TabularCell(4, 4, "bold", new TabularCellStyle(DataType.STRING, null, null, TabularAlign.RIGHT,
                        true, false, 20, "#654321", "#00EEFF", onlyLeft)))).cells();

        assertThat(cells).hasSize(2);
        CellStyle italic = cells.get(0).style();
        assertThat(italic.borders().top()).isEqualTo(new Border(BorderStyle.THIN, "#110000"));
        assertThat(italic.borders().right()).isEqualTo(new Border(BorderStyle.MEDIUM, "#002200"));
        assertThat(italic.borders().bottom()).isEqualTo(new Border(BorderStyle.THICK, "#000033"));
        assertThat(italic.borders().left()).isEqualTo(new Border(BorderStyle.MEDIUM, "#444400"));
        assertThat(italic.align()).isEqualTo(TextAlign.CENTER);
        assertThat(italic.bold()).isNull();
        assertThat(italic.italic()).isTrue();
        assertThat(italic.fontSize()).isEqualTo(14);
        assertThat(italic.color()).isEqualTo("#123456");
        assertThat(italic.backgroundColor()).isEqualTo("#FFEE00");
        assertThat(cells.get(1).style()).isEqualTo(new CellStyle(null, TextAlign.RIGHT, true, null, 20, "#654321",
                "#00EEFF", new Borders(null, null, null, new Border(BorderStyle.THIN, "#550055"))));
    }

    @Test
    void eachImportHasNewIds() {
        byte[] file = export(text(1, 1, "a"));

        assertThat(templates.read(file).cells().getFirst().id())
                .isNotEqualTo(templates.read(file).cells().getFirst().id());
    }

    /** See {@code form.fods}: dashed borders, a hidden row, a formula, another sheet, sizes out of range. */
    @Test
    void aFileOfLibreOffice() throws IOException {
        ReportTemplateImport imported = templates.read(ExcelFiles.libreOffice());

        assertThat(imported.cells()).extracting(cell -> cell.row() + "," + cell.column() + " "
                        + ((Text) cell.content()).text())
                .containsExactly("1,1 销售月报", "3,1 月份", "3,2 ", "3,3 金额", "4,1 2026-06", "4,2 =1+1", "4,3 1,234.50",
                        "5,1 合计", "5,3 ");
        assertThat(imported.columnWidths()).extracting(ColumnWidth::column).containsExactly(1, 2);
        assertThat(imported.columnWidths().get(1).width()).isEqualTo(ColumnWidth.MIN_WIDTH);
        Cell title = imported.cells().getFirst();
        Border thick = new Border(BorderStyle.THICK, "#1F4E78");
        assertThat(List.of(title.rowSpan(), title.columnSpan())).containsExactly(2, 3);
        assertThat(title.style()).isEqualTo(new CellStyle(null, TextAlign.CENTER, true, null, 18, "#1F4E78", "#DDEBF7",
                new Borders(thick, thick, thick, thick)));
        Border dashed = new Border(BorderStyle.THIN, "#FF0000");
        assertThat(imported.cells().get(1).style().borders()).isEqualTo(new Borders(dashed, dashed, dashed, dashed));
        assertThat(imported.cells().get(5).style().fontSize()).isEqualTo(6);
        assertThat(imported.cells().get(6).style().align()).isEqualTo(TextAlign.RIGHT);

        assertThat(imported.notices()).extracting(ReportImportNotice::message).containsExactly(
                "1 个公式没有导入，格子留空", "1 行被隐藏，没有导入", "只导入了第一张可见的工作表，另外 1 张没有导入",
                "3 个格子的边框换成了最接近的样式", "2 个格子的字号有调整", "1 列的列宽有调整");
    }

    /** That would be our mistake, and the answer must not blame the file or quote it. */
    @Test
    void cellsThatAreNoValidTemplateAreNotReturned() {
        ExcelReader broken = mock(ExcelReader.class);
        ReadCell cell = new ReadCell(1, 1, 1, 1, "secret", TabularCellStyle.DEFAULT_STRING);
        when(broken.read(any(), any())).thenReturn(new ReadSheet(1, 1, List.of(), List.of(cell, cell), List.of()));

        assertThatThrownBy(() -> new TemplateImport(new ImportSlots(), broken).read(new byte[0]))
                .isInstanceOf(IllegalStateException.class).hasNoCause()
                .hasMessage("the imported cells are no valid template: REPORT_INVALID [CELLS_OVERLAP]");
    }

    // ---- notices ----------------------------------------------------------------------------------

    /** The reader has all but {@code SIZE_NEAR_LIMIT}, in the same order, so they are passed on as they come. */
    @Test
    void noticesAreThoseOfTheContract() {
        List<String> codes = names(ReportImportNotice.Code.values());
        assertThat(codes).isEqualTo(schemas.get("ReportImportNoticeCode").get("enum"));
        List<String> ofReader = new ArrayList<>(names(ReadNotice.Code.values()));
        ofReader.add("SIZE_NEAR_LIMIT");
        assertThat(ofReader).isEqualTo(codes);
    }

    @ParameterizedTest
    @EnumSource(ReadNotice.Code.class)
    void noticesAreWordedLikeTheContract(ReadNotice.Code code) {
        boolean isColumns = code == ReadNotice.Code.HIDDEN_COLUMNS;
        String expected = isColumns ? messageOfContract("ReportImportNotice", "`HIDDEN_ROWS`").replace("行", "列")
                : messageOfContract("ReportImportNotice", "`" + code + "`");
        Matcher number = Pattern.compile("\\d+").matcher(expected);
        Integer count = number.find() ? Integer.valueOf(number.group()) : null;

        assertThat(ReportImportNotice.of(new ReadNotice(code, count)))
                .isEqualTo(new ReportImportNotice(ReportImportNotice.Code.valueOf(code.name()), count, expected));
    }

    @Test
    void theNoticeOfTheSizeIsWordedLikeTheContract() {
        assertThat(ReportImportNotice.sizeNearLimit(412 * 1024 + 1023).message())
                .isEqualTo(messageOfContract("ReportImportNotice", "`SIZE_NEAR_LIMIT`"));
    }

    // ---- refused ----------------------------------------------------------------------------------

    private ApiException refused(byte[] file) {
        ApiException refused = catchThrowableOfType(ApiException.class, () -> templates.read(file));
        assertThat(refused).isNotNull().hasNoCause();
        return refused;
    }

    private static String withPosition(String message, String position) {
        return message.replaceFirst("\\b(C201|AY5|C5)\\b", position);
    }

    @ParameterizedTest
    @EnumSource(SheetUnreadableException.Reason.class)
    void unreadableFilesAreRefusedAsTheContractSays(SheetUnreadableException.Reason reason) {
        assertThat(names(SheetUnreadableException.Reason.values()))
                .isEqualTo(schemas.get("ReportImportInvalidReason").get("enum"));
        String message = messageOfContract("ReportImportInvalidDetails", "`" + reason + "`");
        boolean hasPosition = message.contains("C5");
        SheetUnreadableException thrown = mock(SheetUnreadableException.class);
        when(thrown.reason()).thenReturn(reason);
        when(thrown.row()).thenReturn(hasPosition ? 12 : null);
        when(thrown.column()).thenReturn(hasPosition ? 28 : null);

        ApiException refused = ReportImportInvalidDetails.exception(thrown);

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_IMPORT_INVALID);
        assertThat(refused).hasMessage(withPosition(message, "AB12")).hasNoCause();
        assertThat(refused.details())
                .isEqualTo(new ReportImportInvalidDetails(reason, hasPosition ? 12 : null, hasPosition ? 28 : null));
    }

    /** With the position of the last cell of each, the one that is too much. */
    private static Map<String, byte[]> largestFiles(int more) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("行数", export(text(1, 1, "a"), text(200 + more, 1, "a")));
        files.put("列数", export(text(1, 1, "a"), text(1, 50 + more, "a")));
        List<TabularCell> cells = new ArrayList<>();
        IntStream.range(0, 2000 + more).forEach(i -> cells.add(
                new TabularCell(i / 50 + 1, i % 50 + 1, null, new TabularCellStyle(DataType.STRING,
                        null, null, null, false, false, null, null, "#FFEE00", null))));
        files.put("格子数", export(cells, List.of()));
        List<TabularMerge> merges = IntStream.range(0, 2000 + more)
                .mapToObj(i -> TabularMerge.ofSpan(i / 25 + 1, i % 25 * 2 + 1, 1, 2)).toList();
        files.put("合并数", export(List.of(), merges));
        return files;
    }

    @ParameterizedTest
    @CsvSource({
            "行数, TEMPLATE_ROWS, 200, 201, 1, A201",
            "列数, TEMPLATE_COLUMNS, 50, 1, 51, AY1",
            "格子数, TEMPLATE_CELLS, 2000, 41, 1, A41",
            "合并数, TEMPLATE_CELLS, 2000, 81, 1, A81"})
    void theLimitsOfATemplate(String what, Limit limit, int max, int row, int column, String position) {
        ReportTemplateImport largest = templates.read(largestFiles(0).get(what));
        assertThat(switch (limit) {
            case TEMPLATE_ROWS -> largest.rowCount();
            case TEMPLATE_COLUMNS -> largest.columnCount();
            default -> largest.cells().size();
        }).isEqualTo(max);

        ApiException refused = refused(largestFiles(1).get(what));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(limit, max, null, row, column));
        assertThat(refused).hasMessage(
                withPosition(messageOfContract("ReportTooLargeDetails", "上传表样，" + what), position));
    }

    /** In characters, of which some are two in UTF-16. */
    @Test
    void theTextOfOneCell() {
        String longest = "😀".repeat(1000);
        assertThat(templates.read(export(text(1, 1, longest))).cells().getFirst().content())
                .isEqualTo(new Text(longest));

        ApiException refused = refused(export(text(1, 1, "a"), text(3, 2, longest + "a")));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_IMPORT_INVALID);
        assertThat(refused.details()).isEqualTo(
                new ReportImportInvalidDetails(SheetUnreadableException.Reason.CELL_TEXT_TOO_LONG, 3, 2));
        assertThat(refused).hasMessage("B3 的文字太长（最多 1000 个字符），请改短后再上传");
    }

    /** Both are {@code TEMPLATE_BYTES}; only the message says which. */
    @Test
    void allTextAndTheBytesOfTheTemplate() {
        List<TabularCell> cells = IntStream.range(0, 525)
                .mapToObj(i -> text(i / 50 + 1, i % 50 + 1, "a".repeat(1000))).toList();
        ApiException tooMuchText = refused(export(cells, List.of()));
        // less text, but three bytes each
        ApiException tooManyBytes = refused(export(cells.subList(0, 200).stream()
                .map(cell -> text(cell.row(), cell.column(), "中".repeat(1000))).toList(), List.of()));

        for (ApiException refused : List.of(tooMuchText, tooManyBytes)) {
            assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
            assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(Limit.TEMPLATE_BYTES, 524_288, null));
        }
        assertThat(tooMuchText).hasMessage(messageOfContract("ReportTooLargeDetails", "上传表样，文字合计"));
        assertThat(tooManyBytes).hasMessage(messageOfContract("ReportTooLargeDetails", "上传表样，模板字节数"));
    }

    @Test
    void theLimitsForTheReader() {
        assertThat(TemplateImport.LIMITS.timeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(TemplateImport.LIMITS.totalTextLength()).isEqualTo(524_288);
        assertThat(TemplateImport.LIMITS.merges()).isEqualTo(2000);
    }

    @Test
    void neitherAnEmptyNorABrokenFile() {
        byte[] file = export(text(1, 1, "a"));

        assertThat(refused(new byte[0])).hasMessage(messageOfContract("ReportImportInvalidDetails", "`NOT_XLSX`"));
        assertThat(refused(Arrays.copyOf(file, file.length / 2)))
                .hasMessage(messageOfContract("ReportImportInvalidDetails", "`CORRUPTED`"));
    }
}
