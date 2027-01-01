package org.aibi.report.imports;

import java.util.Objects;

import org.aibi.export.ReadNotice;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * openapi {@code ReportImportNotice}: something of the file that was not imported or was changed.
 *
 * @param count   {@code null} (left out) for codes that only say that there was some
 * @param message plain text with numbers only, nothing of the file
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportImportNotice(Code code, Integer count, String message) {

    /** Same values and order as {@code ReportImportNoticeCode} in openapi.yaml. */
    public enum Code {
        FORMULAS, COVERED_TEXT, HIDDEN_ROWS, HIDDEN_COLUMNS, OTHER_SHEETS, CONDITIONAL_FORMATS, IMAGES_OR_CHARTS,
        COMMENTS, DATA_VALIDATIONS, ROW_COLUMN_STYLES, TEXT_EFFECTS, BORDER_STYLES, FILL_PATTERNS, ALIGNMENTS,
        FONT_SIZES, COLUMN_WIDTHS, NUMBER_FORMATS, CONTROL_CHARACTERS, SIZE_NEAR_LIMIT
    }

    public ReportImportNotice {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
    }

    static ReportImportNotice of(ReadNotice notice) {
        Integer count = notice.count();
        String message = switch (notice.code()) {
            case FORMULAS -> count + " 个公式没有导入，格子留空";
            case COVERED_TEXT -> count + " 个被合并格盖住的格子里有内容，没有导入";
            case HIDDEN_ROWS -> count + " 行被隐藏，没有导入";
            case HIDDEN_COLUMNS -> count + " 列被隐藏，没有导入";
            case OTHER_SHEETS -> "只导入了第一张可见的工作表，另外 " + count + " 张没有导入";
            case CONDITIONAL_FORMATS -> count + " 条条件格式没有导入，请在设计页重新设置";
            case IMAGES_OR_CHARTS -> "图片、图表和形状没有导入";
            case COMMENTS -> "批注没有导入";
            case DATA_VALIDATIONS -> "数据验证没有导入";
            case ROW_COLUMN_STYLES -> "整行、整列的底色和边框没有导入，只导入了单个格子上设的";
            case TEXT_EFFECTS -> "下划线、删除线、旋转等文字效果没有导入";
            case BORDER_STYLES -> count + " 个格子的边框换成了最接近的样式";
            case FILL_PATTERNS -> count + " 个格子的花纹或渐变换成了单色";
            case ALIGNMENTS -> count + " 个格子的对齐方式换成了最接近的";
            case FONT_SIZES -> count + " 个格子的字号有调整";
            case COLUMN_WIDTHS -> count + " 列的列宽有调整";
            case NUMBER_FORMATS -> count + " 个格子的数字格式不认识，按原始数字导入";
            case CONTROL_CHARACTERS -> count + " 个格子里有不支持的字符，已替换为 ?";
        };
        return new ReportImportNotice(Code.valueOf(notice.code().name()), count, message);
    }

    /** @param bytes of the normal form; shown rounded down, so never as more than there is */
    static ReportImportNotice sizeNearLimit(long bytes) {
        return new ReportImportNotice(Code.SIZE_NEAR_LIMIT, null,
                "模板已有 " + bytes / 1024 + " KB。绑定数据、加条件后会继续变大，最多 512 KB");
    }
}
