package org.aibi.report.imports;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.export.SheetUnreadableException;
import org.aibi.export.SheetUnreadableException.Reason;
import org.aibi.report.template.TemplateParser;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of {@code REPORT_IMPORT_INVALID} (openapi {@code ReportImportInvalidDetails}).
 *
 * @param row    1-based row in the file, {@code null} (left out) for a reason without a position, as is {@code column}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
record ReportImportInvalidDetails(Reason reason, Integer row, Integer column) {

    /** 422 {@code REPORT_IMPORT_INVALID}. */
    static ApiException exception(SheetUnreadableException refused) {
        return new ApiException(ErrorCode.REPORT_IMPORT_INVALID, message(refused),
                new ReportImportInvalidDetails(refused.reason(), refused.row(), refused.column()));
    }

    /** As the contract words them; nothing of the file but the position. */
    private static String message(SheetUnreadableException refused) {
        return switch (refused.reason()) {
            case NOT_XLSX -> "这不是 .xlsx 文件。旧格式 .xls 请在 Excel 里另存为 .xlsx 再上传";
            case ENCRYPTED -> "文件设了打开密码，请去掉密码后再上传";
            case XLSB -> "不支持 .xlsb，请另存为 .xlsx 再上传";
            case MACRO -> "文件含有宏，请另存为不含宏的 .xlsx 再上传";
            case STRICT_OPEN_XML -> "不支持 Strict Open XML 格式，请另存为普通的 .xlsx 再上传";
            case CORRUPTED -> "文件已损坏或结构不对，请用 Excel 打开后重新保存再上传";
            case UNPACKED_TOO_LARGE -> "文件解压后太大，请删掉不需要的工作表、图片和数据再上传";
            case NUMBER_FORMAT_TOO_LONG -> TemplateParser.cellName(refused.row(), refused.column())
                    + " 的数字格式太长（最多 255 个字符），请改短后再上传";
            case CELL_TEXT_TOO_LONG -> TemplateParser.cellName(refused.row(), refused.column())
                    + " 的文字太长（最多 1000 个字符），请改短后再上传";
            case NO_CONTENT -> "第一张可见的工作表里没有可以导入的内容";
            case TOO_COMPLEX -> "文件太复杂，处理超时，请简化后再上传";
        };
    }
}
