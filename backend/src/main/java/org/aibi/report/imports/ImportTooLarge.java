package org.aibi.report.imports;

import org.aibi.common.error.ApiException;
import org.aibi.export.SheetTooLargeException;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateParser;

/**
 * 422 {@code REPORT_TOO_LARGE} of an import. The limits are those of every template, the messages are not (openapi
 * {@code ReportTooLargeDetails}): they say what to change in the file, and alone tell cells from merges and text from
 * bytes.
 */
final class ImportTooLarge {

    private ImportTooLarge() {
    }

    static ApiException exception(SheetTooLargeException refused) {
        return switch (refused.limit()) {
            case ROWS -> at(refused, Limit.TEMPLATE_ROWS, "表样最多 200 行（隐藏的不算），读到 ",
                    " 时超出了。请删掉多余的行，清除空格子的边框和底色，或取消伸到外面的合并后再上传");
            case COLUMNS -> at(refused, Limit.TEMPLATE_COLUMNS, "表样最多 50 列（隐藏的不算），读到 ",
                    " 时超出了。请删掉多余的列，清除空格子的边框和底色，或取消伸到外面的合并后再上传");
            case CELLS -> at(refused, Limit.TEMPLATE_CELLS, "表样最多 2000 个格子，读到 ",
                    " 时超出了。请减少内容，或清除空格子的边框和底色后再上传");
            case MERGES -> at(refused, Limit.TEMPLATE_CELLS, "表样最多 2000 个合并格，读到 ",
                    " 时超出了。请取消一部分合并后再上传");
            case TOTAL_TEXT -> ReportTooLargeDetails.exception(Limit.TEMPLATE_BYTES, refused.max(),
                    "表样里的文字太多，合计最多 524,288 个字符。请减少文字后再上传");
        };
    }

    /** The normal form is over {@link TemplateNormalizer#MAX_BYTES}. */
    static ApiException bytes() {
        return ReportTooLargeDetails.exception(Limit.TEMPLATE_BYTES, TemplateNormalizer.MAX_BYTES,
                "表样太大，转成报表模板后最多 512 KB。请减少格子、边框等样式或文字后再上传");
    }

    private static ApiException at(SheetTooLargeException refused, Limit limit, String before, String after) {
        return ReportTooLargeDetails.exception(limit, refused.max(), refused.row(), refused.column(),
                before + TemplateParser.cellName(refused.row(), refused.column()) + after);
    }
}
