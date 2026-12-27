package org.aibi.export;

import static org.aibi.export.TabularBorder.Line.MEDIUM;
import static org.aibi.export.TabularBorder.Line.THICK;
import static org.aibi.export.TabularBorder.Line.THIN;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.aibi.common.type.DataType;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Fonts, backgrounds, borders and row heights (架构 §2.16.3), read back from the written file. */
class ExcelStyleTest {

    private static final TabularBorder RED = new TabularBorder(MEDIUM, "#FF0000");
    private static final TabularBorder BLUE = new TabularBorder(MEDIUM, "#0000FF");
    private static final TabularBorder THIN_GREEN = new TabularBorder(THIN, "#00FF00");
    private static final TabularBorder THICK_BLACK = new TabularBorder(THICK, null);
    private static final TabularBorder GRID = new TabularBorder(THIN, "#D4D4D4");
    private static final TabularBorders NONE = new TabularBorders(null, null, null, null);

    private final ExcelExporter exporter = new ExcelExporter();

    // ---- fonts and backgrounds -----------------------------------------------------------------------

    @Test
    void fontsAndBackgroundsAreWritten() throws IOException {
        List<TabularCellStyle> styles = List.of(
                style(true, false, null, null, null, null),
                style(false, true, null, null, null, null),
                style(false, false, 6, null, null, null),
                style(false, false, null, "#1a2B3c", null, null),
                style(true, true, 72, "#FFFFFF", "#000000", null),
                style(false, false, null, null, "#ffeedd", null));
        List<TabularCell> cells = new ArrayList<>();
        for (int i = 0; i < styles.size(); i++) {
            cells.add(new TabularCell(1, i + 1, "x", styles.get(i)));
        }
        cells.add(new TabularCell(1, 7, "x", TabularCellStyle.DEFAULT_STRING));

        try (XSSFWorkbook book = write(new TabularSheet("s", 1, 7, null, cells, List.of(), List.of()))) {
            for (int i = 0; i < styles.size(); i++) {
                TabularCellStyle expected = styles.get(i);
                XSSFCellStyle actual = book.getSheetAt(0).getRow(0).getCell(i).getCellStyle();
                XSSFFont font = actual.getFont();
                assertThat(font.getBold()).isEqualTo(expected.bold());
                assertThat(font.getItalic()).isEqualTo(expected.italic());
                assertThat(font.getFontName()).isEqualTo("Calibri");
                assertThat((int) font.getFontHeightInPoints())
                        .isEqualTo(expected.fontSizePt() == null ? 11 : expected.fontSizePt());
                if (expected.color() != null) {
                    assertThat(hex(font.getXSSFColor())).isEqualTo(expected.color());
                }
                if (expected.backgroundColor() == null) {
                    assertThat(actual.getFillPattern()).isEqualTo(FillPatternType.NO_FILL);
                } else {
                    assertThat(actual.getFillPattern()).isEqualTo(FillPatternType.SOLID_FOREGROUND);
                    assertThat(hex(actual.getFillForegroundColorColor())).isEqualTo(expected.backgroundColor());
                }
            }
            // Nothing about the font set: the workbook's own font, not a new one.
            assertThat(book.getSheetAt(0).getRow(0).getCell(5).getCellStyle().getFontIndex()).isZero();
            assertThat(book.getSheetAt(0).getRow(0).getCell(6).getCellStyle().getFontIndex()).isZero();
            assertThat(book.getNumberOfFonts()).isEqualTo(6);
        }
    }

    @Test
    void stylesDoNotReplaceTheRulesAboutValues() throws IOException {
        TabularBorders frame = all(RED);
        List<TabularCell> cells = List.of(
                new TabularCell(1, 1, "=1+1", new TabularCellStyle(DataType.STRING, null, null, null, true, false,
                        null, "#112233", "#EEEEEE", frame)),
                new TabularCell(1, 2, new BigDecimal("-1234567890123456789"), new TabularCellStyle(DataType.DECIMAL,
                        null, null, null, true, false, null, null, null, frame)),
                new TabularCell(1, 3, LocalDate.of(1899, 1, 1), new TabularCellStyle(DataType.DATE, null, null, null,
                        true, false, null, null, null, frame)),
                new TabularCell(1, 4, new BigDecimal("0.5"), new TabularCellStyle(DataType.DECIMAL, null,
                        TabularNumberFormat.percent(1), TabularAlign.CENTER, true, false, null, null, null, frame)),
                new TabularCell(1, 5, "a\u0001", new TabularCellStyle(DataType.STRING, null, null, null, true, false,
                        null, null, null, frame)),
                new TabularCell(1, 6, null, new TabularCellStyle(DataType.STRING, null, null, null, true, false, null,
                        null, null, frame)));

        try (XSSFWorkbook book = write(new TabularSheet("s", 1, 6, null, cells, List.of(), List.of()))) {
            XSSFRow row = book.getSheetAt(0).getRow(0);
            assertThat(row.getCell(0).getCellType()).isEqualTo(CellType.STRING);
            assertThat(row.getCell(0).getStringCellValue()).isEqualTo("=1+1");
            assertThat(row.getCell(0).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(row.getCell(1).getStringCellValue()).isEqualTo("-1234567890123456789");
            assertThat(row.getCell(1).getCellStyle().getQuotePrefixed()).isTrue();
            assertThat(row.getCell(2).getStringCellValue()).isEqualTo("1899-01-01");
            assertThat(row.getCell(3).getNumericCellValue()).isEqualTo(0.5);
            assertThat(row.getCell(3).getCellStyle().getDataFormatString()).isEqualTo("0.0%");
            assertThat(row.getCell(3).getCellStyle().getAlignment()).isEqualTo(HorizontalAlignment.CENTER);
            assertThat(row.getCell(4).getStringCellValue()).isEqualTo("a?");
            assertThat(row.getCell(5).getCellType()).isEqualTo(CellType.BLANK);
            for (int column = 0; column < 6; column++) {
                assertThat(row.getCell(column).getCellStyle().getFont().getBold()).isTrue();
                assertThat(borders(row.getCell(column))).isEqualTo(frame);
            }
        }
    }

    // ---- borders -------------------------------------------------------------------------------------

    @Test
    void eachEdgeIsWrittenWithItsOwnLineAndColor() throws IOException {
        TabularBorders four = new TabularBorders(new TabularBorder(THIN, "#010203"),
                new TabularBorder(MEDIUM, "#aabbcc"), new TabularBorder(THICK, "#FF00FF"), new TabularBorder(THIN, null));
        TabularBorders one = new TabularBorders(null, null, RED, null);

        XSSFSheet sheet = read(new TabularSheet("s", 3, 3, null,
                List.of(cell(1, 1, four), cell(3, 3, one), cell(1, 3, NONE)), List.of(), List.of()));

        assertThat(borders(sheet, 1, 1)).isEqualTo(four);
        assertThat(borders(sheet, 1, 1).left().color()).isEqualTo("#000000");
        assertThat(borders(sheet, 3, 3)).isEqualTo(one);
        assertThat(borders(sheet, 1, 3)).isEqualTo(NONE);
    }

    @Test
    void theFrameOfAMergedCellIsOnEveryCellAlongIt() throws IOException {
        TabularBorders frame = new TabularBorders(RED, BLUE, THIN_GREEN, THICK_BLACK);

        XSSFSheet sheet = read(new TabularSheet("s", 5, 5, null, List.of(cell(2, 2, frame)),
                List.of(new TabularMerge(2, 4, 2, 4)), List.of()));

        for (int row = 1; row <= 5; row++) {
            for (int column = 1; column <= 5; column++) {
                boolean inside = row >= 2 && row <= 4 && column >= 2 && column <= 4;
                assertThat(borders(sheet, row, column)).as("%d,%d", row, column).isEqualTo(!inside ? NONE
                        : new TabularBorders(row == 2 ? RED : null, column == 4 ? BLUE : null,
                                row == 4 ? THIN_GREEN : null, column == 2 ? THICK_BLACK : null));
            }
        }
        assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("x");
        assertThat(sheet.getRow(3).getCell(3).getCellType()).isEqualTo(CellType.BLANK);
    }

    @Test
    void aCellHiddenUnderAMergedOneAddsNoBorders() throws IOException {
        TabularBorders bottom = new TabularBorders(null, null, RED, null);

        XSSFSheet sheet = read(new TabularSheet("s", 2, 2, null,
                List.of(cell(1, 1, bottom), cell(1, 2, all(THICK_BLACK)), cell(2, 1, all(THICK_BLACK))),
                List.of(new TabularMerge(1, 2, 1, 2)), List.of()));

        assertThat(borders(sheet, 1, 1)).isEqualTo(NONE);
        assertThat(borders(sheet, 1, 2)).isEqualTo(NONE);
        assertThat(borders(sheet, 2, 1)).isEqualTo(bottom);
        assertThat(borders(sheet, 2, 2)).isEqualTo(bottom);
    }

    @Test
    void theThickerLineWinsAndIsWrittenToBothCells() throws IOException {
        XSSFSheet sheet = read(new TabularSheet("s", 4, 2, null, List.of(
                cell(1, 1, new TabularBorders(null, THIN_GREEN, RED, null)),
                cell(1, 2, new TabularBorders(null, null, null, THICK_BLACK)),
                cell(2, 1, new TabularBorders(THIN_GREEN, THICK_BLACK, THIN_GREEN, null)),
                cell(2, 2, new TabularBorders(null, null, null, RED)),
                cell(3, 1, new TabularBorders(THICK_BLACK, null, null, null))), List.of(), List.of()));

        assertThat(borders(sheet, 1, 1).right()).isEqualTo(THICK_BLACK);
        assertThat(borders(sheet, 1, 2).left()).isEqualTo(THICK_BLACK);
        assertThat(borders(sheet, 1, 1).bottom()).isEqualTo(RED);
        assertThat(borders(sheet, 2, 1).top()).isEqualTo(RED);
        assertThat(borders(sheet, 2, 1).right()).isEqualTo(THICK_BLACK);
        assertThat(borders(sheet, 2, 2).left()).isEqualTo(THICK_BLACK);
        assertThat(borders(sheet, 2, 1).bottom()).isEqualTo(THICK_BLACK);
        assertThat(borders(sheet, 3, 1).top()).isEqualTo(THICK_BLACK);
    }

    @Test
    void ofTwoEquallyThickLinesTheLeftOrUpperOneWins() throws IOException {
        XSSFSheet sheet = read(new TabularSheet("s", 2, 2, null,
                List.of(cell(1, 1, all(RED)), cell(1, 2, all(BLUE)), cell(2, 1, all(BLUE))), List.of(), List.of()));

        assertThat(borders(sheet, 1, 1)).isEqualTo(all(RED));
        assertThat(borders(sheet, 1, 2)).isEqualTo(new TabularBorders(BLUE, BLUE, BLUE, RED));
        assertThat(borders(sheet, 2, 1)).isEqualTo(new TabularBorders(RED, BLUE, BLUE, BLUE));
    }

    @Test
    void anEdgeSetByOneCellStaysWithThatCell() throws IOException {
        XSSFSheet sheet = read(new TabularSheet("s", 1, 2, null,
                List.of(cell(1, 1, new TabularBorders(null, RED, null, null)), cell(1, 2, null)), List.of(),
                List.of()));

        assertThat(borders(sheet, 1, 1).right()).isEqualTo(RED);
        assertThat(borders(sheet, 1, 2)).isEqualTo(NONE);
    }

    // ---- line above the repeated header --------------------------------------------------------------

    /** Title over the whole width; below it the header: a merged cell, a normal one and an empty place. */
    private static TabularSheet titleAndHeader(TabularBorders title, TabularBorders header, TabularPage page) {
        return new TabularSheet("s", 4, 4, null,
                List.of(cell(1, 1, title), cell(2, 1, header), cell(2, 3, header), cell(4, 1, null)),
                List.of(new TabularMerge(1, 1, 1, 4), new TabularMerge(2, 3, 1, 2)), List.of(), page);
    }

    @Test
    void theLineUnderTheTitleIsAlsoAboveEveryHeaderCell() throws IOException {
        XSSFSheet sheet = read(titleAndHeader(new TabularBorders(null, null, RED, null), null, page(2, 3, false)));

        for (int column = 1; column <= 4; column++) {
            assertThat(borders(sheet, 1, column)).isEqualTo(new TabularBorders(null, null, RED, null));
            assertThat(borders(sheet, 2, column)).as("column %d", column)
                    .isEqualTo(new TabularBorders(RED, null, null, null));
            assertThat(borders(sheet, 3, column)).isEqualTo(NONE);
        }
        assertThat(sheet.getRow(1).getCell(3).getCellType()).isEqualTo(CellType.BLANK);
    }

    @Test
    void theLineAboveTheHeaderIsTheOneThatWins() throws IOException {
        XSSFSheet sheet = read(titleAndHeader(new TabularBorders(null, null, RED, null),
                new TabularBorders(THICK_BLACK, null, null, null), page(2, 2, false)));

        for (int column = 1; column <= 3; column++) {
            assertThat(borders(sheet, 1, column).bottom()).isEqualTo(THICK_BLACK);
            assertThat(borders(sheet, 2, column).top()).isEqualTo(THICK_BLACK);
        }
        assertThat(borders(sheet, 2, 4).top()).isEqualTo(RED);
    }

    @Test
    void withoutAHeaderBelowTheTitleNothingIsAdded() throws IOException {
        TabularBorders bottom = new TabularBorders(null, null, RED, null);
        for (TabularPage page : new TabularPage[] {null, page(null, null, false), page(1, 2, false),
                page(3, 3, false)}) {
            XSSFSheet sheet = read(titleAndHeader(bottom, null, page));

            assertThat(borders(sheet, 1, 1)).isEqualTo(bottom);
            for (int column = 1; column <= 4; column++) {
                assertThat(borders(sheet, 2, column)).isEqualTo(NONE);
            }
            assertThat(sheet.getRow(1).getCell(3)).isNull();
        }
    }

    // ---- grid lines on backgrounds -------------------------------------------------------------------

    private static TabularSheet filled(TabularPage page) {
        TabularCellStyle fill = style(false, false, null, null, "#DDEEFF", null);
        return new TabularSheet("s", 4, 4, null,
                List.of(new TabularCell(1, 1, "a", fill), new TabularCell(1, 2, "b", fill),
                        new TabularCell(1, 4, "plain", TabularCellStyle.DEFAULT_STRING),
                        new TabularCell(3, 2, "merged", fill)),
                List.of(new TabularMerge(3, 4, 2, 4)), List.of(), page);
    }

    @Test
    void withGridLinesOnlyCellsWithABackgroundGetThinBorders() throws IOException {
        XSSFSheet sheet = read(filled(page(null, null, true)));

        assertThat(borders(sheet, 1, 1)).isEqualTo(all(GRID));
        assertThat(borders(sheet, 1, 2)).isEqualTo(all(GRID));
        assertThat(borders(sheet, 1, 4)).isEqualTo(NONE);
        assertThat(borders(sheet, 1, 3)).isEqualTo(NONE);
        assertThat(borders(sheet, 3, 2)).isEqualTo(new TabularBorders(GRID, null, null, GRID));
        assertThat(borders(sheet, 3, 3)).isEqualTo(new TabularBorders(GRID, null, null, null));
        assertThat(borders(sheet, 3, 4)).isEqualTo(new TabularBorders(GRID, GRID, null, null));
        assertThat(borders(sheet, 4, 2)).isEqualTo(new TabularBorders(null, null, GRID, GRID));
        assertThat(borders(sheet, 4, 3)).isEqualTo(new TabularBorders(null, null, GRID, null));
        assertThat(borders(sheet, 4, 4)).isEqualTo(new TabularBorders(null, GRID, GRID, null));
    }

    @Test
    void withoutGridLinesOrPageABackgroundGetsNoBorders() throws IOException {
        for (TabularPage page : new TabularPage[] {null, page(null, null, false)}) {
            XSSFSheet sheet = read(filled(page));

            for (int row = 1; row <= 4; row++) {
                for (int column = 1; column <= 4; column++) {
                    assertThat(borders(sheet, row, column)).isEqualTo(NONE);
                }
            }
        }
    }

    @Test
    void gridLinesDoNotReplaceALineOnEitherSideOfTheEdge() throws IOException {
        XSSFSheet sheet = read(new TabularSheet("s", 2, 2, null, List.of(
                cell(1, 1, new TabularBorders(null, RED, null, null)),
                new TabularCell(1, 2, "x", style(false, false, null, null, "#DDEEFF",
                        new TabularBorders(BLUE, null, null, null)))), List.of(), List.of(), page(null, null, true)));

        assertThat(borders(sheet, 1, 1)).isEqualTo(new TabularBorders(null, RED, null, null));
        assertThat(borders(sheet, 1, 2)).isEqualTo(new TabularBorders(BLUE, GRID, GRID, null));
    }

    // ---- all border rules together -------------------------------------------------------------------

    /** Compares with the rules applied to every place of a small grid, without the shortcuts of the exporter. */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10})
    void randomSheetsFollowTheBorderRules(long seed) throws IOException {
        Random random = new Random(seed);
        for (int run = 0; run < 20; run++) {
            int rows = 2 + random.nextInt(7);
            int columns = 1 + random.nextInt(7);
            // Cell that covers each place: itself, or the first one of its merged region.
            TabularCell[][] owner = new TabularCell[rows + 2][columns + 2];
            List<TabularCell> cells = new ArrayList<>();
            List<TabularMerge> merges = new ArrayList<>();
            for (int row = 1; row <= rows; row++) {
                for (int column = 1; column <= columns; column++) {
                    if (owner[row][column] != null || random.nextInt(4) == 0) {
                        continue;
                    }
                    TabularCell cell = new TabularCell(row, column, "x", style(false, false, null, null,
                            random.nextInt(3) == 0 ? "#DDEEFF" : null, random.nextInt(2) == 0 ? null
                                    : new TabularBorders(line(random), line(random), line(random), line(random))));
                    cells.add(cell);
                    int lastRow = Math.min(rows, row + random.nextInt(3));
                    int lastColumn = column;
                    int wanted = Math.min(columns, column + random.nextInt(3));
                    while (lastColumn < wanted && owner[row][lastColumn + 1] == null) {
                        lastColumn++;
                    }
                    for (int r = row; r <= lastRow; r++) {
                        for (int c = column; c <= lastColumn; c++) {
                            owner[r][c] = cell;
                        }
                    }
                    if (lastRow > row || lastColumn > column) {
                        merges.add(new TabularMerge(row, lastRow, column, lastColumn));
                    }
                }
            }
            Integer header = random.nextBoolean() ? 1 + random.nextInt(rows) : null;
            boolean gridLines = random.nextBoolean();

            XSSFSheet sheet = read(new TabularSheet("s", rows, columns, null, cells, merges, List.of(),
                    page(header, header, gridLines)));

            for (int row = 1; row <= rows; row++) {
                for (int column = 1; column <= columns; column++) {
                    TabularCell own = owner[row][column];
                    TabularBorders expected = new TabularBorders(
                            expected(own, owner[row - 1][column], 0, gridLines, header != null && header == row),
                            expected(own, owner[row][column + 1], 1, gridLines, false),
                            expected(own, owner[row + 1][column], 2, gridLines, false),
                            expected(own, owner[row][column - 1], 3, gridLines, false));
                    assertThat(borders(sheet, row, column)).as("seed %d, run %d, cell %d,%d", seed, run, row, column)
                            .isEqualTo(expected);
                }
            }
        }
    }

    private static TabularBorder line(Random random) {
        int kind = random.nextInt(5);
        return kind > 2 ? null : new TabularBorder(TabularBorder.Line.values()[kind],
                random.nextBoolean() ? "#FF0000" : "#0000FF");
    }

    /** @param side 0 top, 1 right, 2 bottom, 3 left */
    private static TabularBorder expected(TabularCell own, TabularCell across, int side, boolean gridLines,
            boolean header) {
        if (own != null && own == across) {
            return null;
        }
        TabularBorder mine = side(own, side);
        TabularBorder theirs = side(across, (side + 2) % 4);
        if (mine != null && theirs != null) {
            int thicker = mine.line().compareTo(theirs.line());
            boolean first = side == 1 || side == 2;
            return thicker > 0 || (thicker == 0 && first) ? mine : theirs;
        }
        if (mine != null) {
            return mine;
        }
        if (theirs != null) {
            return header ? theirs : null;
        }
        return gridLines && own != null && own.style().backgroundColor() != null ? GRID : null;
    }

    private static TabularBorder side(TabularCell cell, int side) {
        TabularBorders borders = cell == null || cell.style().borders() == null ? NONE : cell.style().borders();
        return switch (side) {
            case 0 -> borders.top();
            case 1 -> borders.right();
            case 2 -> borders.bottom();
            default -> borders.left();
        };
    }

    // ---- number of styles ----------------------------------------------------------------------------

    @Test
    void stylesGrowWithTheCombinationsNotWithTheCells() throws IOException {
        int rows = 10_000;
        int columns = 10;
        List<TabularCellStyle> styles = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            TabularBorder line = new TabularBorder(TabularBorder.Line.values()[i % 3], "#0000FF");
            styles.add(new TabularCellStyle(DataType.INTEGER, null, null, null, i % 2 == 0, false, 8 + i % 5,
                    String.format("#%06X", i % 40), String.format("#%06X", i), i % 4 == 0 ? all(line) : null));
        }
        List<TabularCell> cells = new ArrayList<>(rows * columns);
        for (int row = 1; row <= rows; row++) {
            for (int column = 1; column <= columns; column++) {
                // One style per row: neighbors to the left and right agree on their edge.
                cells.add(new TabularCell(row, column, row, styles.get(row % styles.size())));
            }
        }

        try (XSSFWorkbook book = write(new TabularSheet("s", rows, columns, null, cells, List.of(), List.of(),
                page(null, null, false)))) {
            // One more is the default style of the workbook.
            assertThat(book.getNumCellStyles()).isEqualTo(styles.size() + 1);
            assertThat(book.getNumberOfFonts()).isEqualTo(40 + 1);
            Set<Short> used = new HashSet<>();
            book.getSheetAt(0).forEach(row -> row.forEach(cell -> used.add(cell.getCellStyle().getIndex())));
            assertThat(used).hasSize(styles.size());
            XSSFCell last = book.getSheetAt(0).getRow(rows - 1).getCell(columns - 1);
            assertThat(last.getNumericCellValue()).isEqualTo(rows);
            assertThat(borders(last)).isEqualTo(styles.get(0).borders());
        }
    }

    /** Unused entries left behind by building a style step by step made the export slow. */
    @Test
    void eachCombinationLeavesOneFontOneFillAndOneBorder() throws IOException {
        int combinations = 300;
        List<TabularCell> cells = new ArrayList<>();
        for (int i = 0; i < combinations; i++) {
            String color = String.format("#%06X", i);
            // Not next to each other, so that no edge is shared. The second cell only differs in its alignment.
            cells.add(new TabularCell(2 * i + 1, 1, "x", style(true, false, 12, color, color,
                    all(new TabularBorder(THIN, color)))));
            cells.add(new TabularCell(2 * i + 1, 3, "x", new TabularCellStyle(DataType.STRING, null, null,
                    TabularAlign.RIGHT, true, false, 12, color, color, all(new TabularBorder(THIN, color)))));
        }

        try (XSSFWorkbook book = write(new TabularSheet("s", 2 * combinations, 3, null, cells, List.of(),
                List.of()))) {
            // The others belong to every workbook: a default font and border, and two fills.
            assertThat(book.getStylesSource().getBorders()).hasSize(combinations + 1);
            assertThat(book.getStylesSource().getFills()).hasSize(combinations + 2);
            assertThat(book.getStylesSource().getFonts()).hasSize(combinations + 1);
            assertThat(book.getNumCellStyles()).isEqualTo(2 * combinations + 1);
        }
    }

    // ---- row heights ---------------------------------------------------------------------------------

    @Test
    void onlyMergedCellsOverSeveralRowsGetHeightsForALargeFont() throws IOException {
        TabularCellStyle large = style(false, false, 36, null, null, null);
        List<TabularCell> cells = List.of(
                new TabularCell(1, 1, "title", large),
                new TabularCell(2, 1, "alone", large),
                new TabularCell(3, 1, "two rows", large),
                // Needs less than its three rows have.
                new TabularCell(5, 1, "enough", style(false, false, 24, null, null, null)),
                new TabularCell(8, 1, "beside a large one", large),
                new TabularCell(8, 3, "large", large),
                new TabularCell(10, 1, "small", style(false, false, 8, null, null, null)),
                new TabularCell(12, 1, null, large));
        List<TabularMerge> merges = List.of(new TabularMerge(1, 1, 1, 3), new TabularMerge(3, 4, 1, 3),
                new TabularMerge(5, 7, 1, 3), new TabularMerge(8, 9, 1, 2), new TabularMerge(10, 11, 1, 2),
                new TabularMerge(12, 13, 1, 2));

        XSSFSheet sheet = read(new TabularSheet("s", 13, 3, null, cells, merges, List.of()));

        for (int row = 1; row <= 13; row++) {
            XSSFRow actual = sheet.getRow(row - 1);
            if (row == 3 || row == 4) {
                assertThat(actual.getCTRow().getCustomHeight()).isTrue();
                assertThat(actual.getHeightInPoints()).isBetween(24f, 25f);
            } else if (actual != null) {
                assertThat(actual.getCTRow().isSetHt()).as("row %d", row).isFalse();
            }
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------

    private static TabularCellStyle style(boolean bold, boolean italic, Integer size, String color, String background,
            TabularBorders borders) {
        return new TabularCellStyle(DataType.STRING, null, null, null, bold, italic, size, color, background, borders);
    }

    private static TabularCell cell(int row, int column, TabularBorders borders) {
        return new TabularCell(row, column, "x", style(false, false, null, null, null, borders));
    }

    private static TabularBorders all(TabularBorder border) {
        return new TabularBorders(border, border, border, border);
    }

    private static TabularPage page(Integer firstHeaderRow, Integer lastHeaderRow, boolean gridLines) {
        return new TabularPage(TabularPage.Paper.A4, true, 10, 10, 15, 10, firstHeaderRow, lastHeaderRow, gridLines);
    }

    private XSSFWorkbook write(TabularSheet sheet) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(exporter.exportXlsx(sheet)));
    }

    private XSSFSheet read(TabularSheet sheet) throws IOException {
        try (XSSFWorkbook book = write(sheet)) {
            return book.getSheetAt(0);
        }
    }

    /** 1-based; a place without a cell has no borders. */
    private static TabularBorders borders(XSSFSheet sheet, int row, int column) {
        XSSFRow found = sheet.getRow(row - 1);
        XSSFCell cell = found == null ? null : found.getCell(column - 1);
        return cell == null ? NONE : borders(cell);
    }

    private static TabularBorders borders(XSSFCell cell) {
        XSSFCellStyle style = cell.getCellStyle();
        return new TabularBorders(border(style.getBorderTop(), style.getTopBorderXSSFColor()),
                border(style.getBorderRight(), style.getRightBorderXSSFColor()),
                border(style.getBorderBottom(), style.getBottomBorderXSSFColor()),
                border(style.getBorderLeft(), style.getLeftBorderXSSFColor()));
    }

    private static TabularBorder border(BorderStyle line, XSSFColor color) {
        return line == BorderStyle.NONE ? null
                : new TabularBorder(TabularBorder.Line.valueOf(line.name()), hex(color));
    }

    private static String hex(XSSFColor color) {
        assertThat(color.getARGBHex()).startsWith("FF").hasSize(8);
        return "#" + color.getARGBHex().substring(2);
    }
}
