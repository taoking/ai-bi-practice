package org.aibi.report.template;

import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parent;

/**
 * One of the two directions a report grows in. Every rule about parents, blocks and layout is the same for both, with
 * rows and columns swapped, so it is written once for an axis (CR-008 §3.3, 架构 §2.15.5).
 */
public enum Axis {

    /** Which rows a cell takes: left parents, cells expanding {@code DOWN}. */
    ROWS(Expand.DOWN),
    /** Which columns a cell takes: up parents, cells expanding {@code RIGHT}. */
    COLUMNS(Expand.RIGHT);

    private final Expand expand;

    Axis(Expand expand) {
        this.expand = expand;
    }

    public Axis other() {
        return this == ROWS ? COLUMNS : ROWS;
    }

    /** First template row or column of a cell. */
    public int first(Cell cell) {
        return this == ROWS ? cell.row() : cell.column();
    }

    /** Last template row or column of a cell, inclusive; differs from {@link #first} for a manually merged cell. */
    public int last(Cell cell) {
        return this == ROWS ? cell.lastRow() : cell.lastColumn();
    }

    /** Whether the cell may be a parent along this axis. A {@code DETAIL} only expands {@code DOWN}. */
    public boolean expands(Cell cell) {
        return cell.expand() == expand
                && (cell.content() instanceof Group || (this == ROWS && cell.content() instanceof Detail));
    }

    /** {@code leftParent} or {@code upParent} as the template has it; {@code null} when left out. */
    Parent declaredParent(Cell cell) {
        return this == ROWS ? cell.leftParent() : cell.upParent();
    }

    Expand expand() {
        return expand;
    }

    /** The key of {@link #declaredParent} in the template. */
    String parentKey() {
        return this == ROWS ? "leftParent" : "upParent";
    }

    // Words for messages.

    String parentLabel() {
        return this == ROWS ? "左父格" : "上父格";
    }

    String directionLabel() {
        return this == ROWS ? "向下" : "向右";
    }

    String unitLabel() {
        return this == ROWS ? "行" : "列";
    }
}
