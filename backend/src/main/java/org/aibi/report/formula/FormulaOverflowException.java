package org.aibi.report.formula;

import org.aibi.report.template.ReportTemplate.Cell;

/** A formula came to a number of 1E308 or more, positive or negative (openapi {@code FORMULA_OVERFLOW}). */
@SuppressWarnings("serial")
public final class FormulaOverflowException extends RuntimeException {

    private final Cell cell;

    FormulaOverflowException(Cell cell) {
        super("cell " + cell.id());
        this.cell = cell;
    }

    /** The one with the formula. */
    public Cell cell() {
        return cell;
    }
}
