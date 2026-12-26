package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.export.TabularAlign;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.export.TabularNumberFormat;
import org.aibi.export.TabularSheet;
import org.aibi.export.TabularTimeGrain;
import org.aibi.query.result.TimeGrain;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.NumberFormatType;
import org.aibi.report.template.ReportTemplate.TextAlign;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReportExportAdapterTest {

    private static final Instant GENERATED_AT = Instant.parse("2026-12-25T16:05:09.123456Z");

    // ---- the sheet -----------------------------------------------------------------------------------

    @Test
    void cellsMergesWidthsAndStylesAreTakenOneToOneAndTheFooterFollows() {
        ReportResult result = new ReportResult(4, 3, Arrays.asList(120, null, 80),
                List.of(new ReportResult.Cell(1, 1, null, 3, "标题", 0),
                        new ReportResult.Cell(2, 1, 3, null, LocalDate.of(2026, 6, 1), 1),
                        new ReportResult.Cell(2, 2, 2, 2, new BigDecimal("0.25"), 2),
                        new ReportResult.Cell(4, 2, null, null, null, 3)),
                List.of(new ReportResult.Style(DataType.STRING, null, null, TextAlign.CENTER),
                        new ReportResult.Style(DataType.DATE, TimeGrain.MONTH),
                        new ReportResult.Style(DataType.DECIMAL, null,
                                new NumberFormat(NumberFormatType.PERCENT, 1, null), TextAlign.LEFT),
                        new ReportResult.Style(DataType.INTEGER, null,
                                new NumberFormat(NumberFormatType.INTEGER, null, false), null)),
                List.of(new ReportResult.Notice("A", "第一条提示"), new ReportResult.Notice("B", "第二条提示")),
                GENERATED_AT);

        TabularSheet sheet = ReportExportAdapter.toSheet("月报", result, ZoneId.of("Asia/Shanghai"));

        assertThat(sheet).isEqualTo(new TabularSheet("月报", 4, 3, Arrays.asList(120, null, 80),
                List.of(new TabularCell(1, 1, "标题",
                                new TabularCellStyle(DataType.STRING, null, null, TabularAlign.CENTER)),
                        new TabularCell(2, 1, LocalDate.of(2026, 6, 1),
                                new TabularCellStyle(DataType.DATE, TabularTimeGrain.MONTH, null, null)),
                        new TabularCell(2, 2, new BigDecimal("0.25"), new TabularCellStyle(DataType.DECIMAL, null,
                                TabularNumberFormat.percent(1), TabularAlign.LEFT)),
                        new TabularCell(4, 2, null, new TabularCellStyle(DataType.INTEGER, null,
                                TabularNumberFormat.integer(false), null))),
                List.of(new TabularMerge(1, 1, 1, 3), new TabularMerge(2, 4, 1, 1), new TabularMerge(2, 3, 2, 3)),
                List.of("取数时间：2026-12-26 00:05:09（Asia/Shanghai，UTC+08:00）", "第一条提示", "第二条提示")));
    }

    /** As on the page, not Excel's own TRUE and FALSE (openapi {@code exportReport}). */
    @Test
    void booleansBecomeTheTextOfThePageAndAnEmptyOneStaysEmpty() {
        ReportResult result = new ReportResult(3, 1, null,
                List.of(new ReportResult.Cell(1, 1, null, null, true, 0),
                        new ReportResult.Cell(2, 1, null, null, false, 0),
                        new ReportResult.Cell(3, 1, null, null, null, 0)),
                List.of(new ReportResult.Style(DataType.BOOLEAN, null)), List.of(), GENERATED_AT);

        assertThat(ReportExportAdapter.toSheet("x", result, ZoneOffset.UTC).cells()).containsExactly(
                new TabularCell(1, 1, "是", TabularCellStyle.DEFAULT_BOOLEAN),
                new TabularCell(2, 1, "否", TabularCellStyle.DEFAULT_BOOLEAN),
                new TabularCell(3, 1, null, TabularCellStyle.DEFAULT_BOOLEAN));
    }

    /** The last two are the hour that comes twice when daylight saving time ends. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            2026-06-30T17:00:00Z | Asia/Shanghai    | 2026-07-01 01:00:00（Asia/Shanghai，UTC+08:00）
            2026-06-30T17:00:00Z | UTC              | 2026-06-30 17:00:00（UTC，UTC+00:00）
            2026-06-30T17:00:00Z | Etc/GMT-8        | 2026-07-01 01:00:00（Etc/GMT-8，UTC+08:00）
            2026-11-01T05:30:00Z | America/New_York | 2026-11-01 01:30:00（America/New_York，UTC-04:00）
            2026-11-01T06:30:00Z | America/New_York | 2026-11-01 01:30:00（America/New_York，UTC-05:00）
            """)
    void theFooterHasTheQueryTimeInTheGivenZoneAndNamesIt(Instant generatedAt, String zone, String expected) {
        ReportResult result = new ReportResult(1, 1, List.of(), List.of(), List.of(), generatedAt);

        assertThat(ReportExportAdapter.toSheet("x", result, ZoneId.of(zone)).footerLines())
                .containsExactly("取数时间：" + expected);
    }

    /** The enums of {@code export} are its own; a value added on this side only would fail an export. */
    @Test
    void everyGrainFormatAndAlignmentHasItsCounterpart() {
        assertThat(TabularTimeGrain.values()).extracting(Enum::name)
                .containsExactlyElementsOf(names(TimeGrain.values()));
        assertThat(TabularNumberFormat.Type.values()).extracting(Enum::name)
                .containsExactlyElementsOf(names(NumberFormatType.values()));
        assertThat(TabularAlign.values()).extracting(Enum::name)
                .containsExactlyElementsOf(names(TextAlign.values()));
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    @ParameterizedTest
    @EnumSource(DataType.class)
    void everyDataTypeCanBeEmptyInASheet(DataType type) {
        ReportResult result = new ReportResult(1, 1, List.of(new ReportResult.Cell(1, 1, null, null, null, 0)),
                List.of(new ReportResult.Style(type, null)), List.of(), GENERATED_AT);

        TabularSheet sheet = ReportExportAdapter.toSheet("x", result, ZoneOffset.UTC);

        assertThat(sheet.cells()).containsExactly(new TabularCell(1, 1, null, TabularCellStyle.of(type)));
        assertThat(sheet.columnWidthsPx()).isNull();
        assertThat(sheet.merges()).isEmpty();
    }

    // ---- the file name -------------------------------------------------------------------------------

    /** Name, ASCII fallback and the decoded {@code filename*}, both without the extension. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "Sales 2026           | Sales 2026        | Sales 2026",
            "月度报表             | report            | 月度报表",
            "华东 2026-06         | __ 2026-06        | 华东 2026-06",
            "a😀b                 | a_b               | a😀b",
            "a\"b                 | a b               | a b",
            "a;b                  | a b               | a b",
            "a/b\\c               | a b c             | a b c",
            "../../etc/passwd     | .. .. etc passwd  | .. .. etc passwd",
            "50% off's (*)        | 50_ off's (*)     | 50% off's (*)",
            "%0d%0aX: y           | _0d_0aX: y        | %0d%0aX: y",
    })
    void theNameIsCleanedForBothParameters(String name, String ascii, String full) {
        assertName(name, ascii, full);
    }

    @Test
    void controlCharactersCannotEndTheHeader() {
        assertName("a\r\nSet-Cookie: x=1", "a  Set-Cookie: x=1", "a  Set-Cookie: x=1");
        assertName("a\tb\u0000c\u007Fd\u0085e", "a b c d e", "a b c d e");
        assertName("a\u2028b\u2029c\u202Ed\u2066e\u200Ff", "a b c d e f", "a b c d e f");
        assertName("\"; filename=\"evil.exe", "filename= evil.exe", "filename= evil.exe");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "///", "\r\n", "\";\\/", "\u202E"})
    void aNameWithNothingLeftIsReplaced(String name) {
        assertName(name, "report", "report");
    }

    private static void assertName(String name, String ascii, String full) {
        String header = ReportExportAdapter.contentDisposition(name);

        // Printable ASCII, and exactly one quoted string: nothing of the name can add a parameter or a header.
        assertThat(header).matches("attachment; filename=\"[ -~&&[^\"\\\\;/%]]+\"; "
                + "filename\\*=UTF-8''(?:[A-Za-z0-9!#$&+.^_`|~-]|%[0-9A-F]{2})+");
        assertThat(header).startsWith("attachment; filename=\"" + ascii + ".xlsx\"; ");
        String encoded = header.substring(header.indexOf("''") + 2).replace("+", "%2B");
        assertThat(URLDecoder.decode(encoded, StandardCharsets.UTF_8)).isEqualTo(full + ".xlsx");
    }
}
