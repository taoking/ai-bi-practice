package org.aibi.report.formula;

import org.aibi.common.type.DataType;

/** Type of a value in a formula (openapi {@code ReportFormulaContent}). Nothing is converted from one to another. */
public enum FormulaType {
    NUMBER("数字"), TEXT("文字"), DATE("日期"), DATETIME("日期时间"), BOOLEAN("布尔值");

    private final String label;

    FormulaType(String label) {
        this.label = label;
    }

    /** For messages. */
    String label() {
        return label;
    }

    static FormulaType of(DataType type) {
        return switch (type) {
            case INTEGER, DECIMAL -> NUMBER;
            case STRING -> TEXT;
            case DATE -> DATE;
            case DATETIME -> DATETIME;
            case BOOLEAN -> BOOLEAN;
            case UNKNOWN -> throw new IllegalArgumentException("refused in step 4: " + type);
        };
    }
}
