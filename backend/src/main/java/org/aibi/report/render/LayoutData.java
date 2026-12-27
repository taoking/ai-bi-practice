package org.aibi.report.render;

import java.util.List;

import org.aibi.query.result.Aggregation;

/** Data read by {@link ReportLayout}; decoupled from {@code QueryService} so layout can be tested in memory. */
interface LayoutData {

    /** Distinct child group numbers (ascending = display order) for {@code groupCellId} under parent group numbers. */
    int[] groupChildren(String groupCellId, int[] parentGroupNumbers);

    /** Display value of {@code groupCellId} for 1-based {@code groupNumber}. */
    Object groupValue(String groupCellId, int groupNumber);

    /** Detail row value arrays for {@code detailCellId} under parent group numbers, in query order. */
    List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers);

    /** Column value of {@code cellId} ({@code DETAIL} itself or child {@code VALUE}) from one detail row. */
    Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId);

    /** Aggregated value for {@code aggCellId} under {@code groupNumbers}; empty groups give 0 for COUNT/COUNT_DISTINCT. */
    Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers);

    /**
     * Unique value for standalone {@code VALUE} cell {@code valueCellId} under {@code groupNumbers}, or {@code null}.
     *
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_DATA_INVALID} with {@code ValueNotUniqueDetails}, as
     *                                            {@code query} has it, when there are several values
     */
    Object uniqueValue(String valueCellId, int[] groupNumbers);
}
