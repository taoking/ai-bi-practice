package org.aibi.export;

import org.apache.poi.ss.usermodel.PageMargin;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFSheet;

/** Writes a {@link TabularPage} and estimates the height of the wrapped lines below the table (架构 §2.16.3). */
final class PageSetup {

    static final String PAGE_NUMBER = "第 &P 页 / 共 &N 页";
    static final float LINE_HEIGHT_PT = 15f;
    static final float MAX_ROW_HEIGHT_PT = 409f;

    private static final double MM_PER_INCH = 25.4;
    /** Height of the page number, centered in the bottom margin. */
    private static final int PAGE_NUMBER_MM = 4;
    /** Chinese characters are slightly wider than two digits, and a line rarely breaks exactly at its end. */
    private static final double USABLE_WIDTH = 0.93;
    /** From Hangul Jamo on, characters are counted as wide; before it are the Latin and similar alphabets. */
    private static final int FIRST_WIDE_CODE_POINT = 0x1100;

    private PageSetup() {
    }

    static void apply(SXSSFSheet sheet, TabularPage page) {
        PrintSetup setup = sheet.getPrintSetup();
        setup.setPaperSize(switch (page.paper()) {
            case A3 -> PrintSetup.A3_PAPERSIZE;
            case A4 -> PrintSetup.A4_PAPERSIZE;
            case A5 -> PrintSetup.A5_PAPERSIZE;
            case LETTER -> PrintSetup.LETTER_PAPERSIZE;
        });
        setup.setLandscape(page.landscape());
        sheet.setFitToPage(true);
        setup.setFitWidth((short) 1);
        setup.setFitHeight((short) 0);

        sheet.setMargin(PageMargin.TOP, page.topMm() / MM_PER_INCH);
        sheet.setMargin(PageMargin.RIGHT, page.rightMm() / MM_PER_INCH);
        sheet.setMargin(PageMargin.BOTTOM, page.bottomMm() / MM_PER_INCH);
        sheet.setMargin(PageMargin.LEFT, page.leftMm() / MM_PER_INCH);
        sheet.setMargin(PageMargin.FOOTER, Math.max(0, page.bottomMm() - PAGE_NUMBER_MM) / 2.0 / MM_PER_INCH);
        sheet.getFooter().setCenter(PAGE_NUMBER);

        sheet.setPrintGridlines(page.gridLines());
        if (page.firstHeaderRow() != null) {
            sheet.setRepeatingRows(new CellRangeAddress(page.firstHeaderRow() - 1, page.lastHeaderRow() - 1, -1, -1));
        }
    }

    /**
     * Height of {@code text} wrapped to a width: Excel never fits the row height to a merged cell.
     *
     * @param width in 1/256 of a digit
     */
    static float wrappedHeight(String text, long width) {
        int perLine = (int) Math.max(1, width * USABLE_WIDTH / 256);
        int lines = 1;
        int used = 0;
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c == '\n') {
                lines++;
                used = 0;
                continue;
            }
            int charWidth = c >= FIRST_WIDE_CODE_POINT ? 2 : 1;
            if (used > 0 && used + charWidth > perLine) {
                lines++;
                used = 0;
            }
            used += charWidth;
        }
        return Math.min(MAX_ROW_HEIGHT_PT, lines * LINE_HEIGHT_PT);
    }
}
