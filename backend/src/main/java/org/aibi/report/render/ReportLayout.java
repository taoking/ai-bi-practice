package org.aibi.report.render;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;

import org.aibi.common.error.ApiException;
import org.aibi.common.type.DataType;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.formula.CellCopies;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.formula.FormulaEvaluator;
import org.aibi.report.formula.FormulaOverflowException;
import org.aibi.report.formula.FormulaType;
import org.aibi.report.render.AxisLayout.Placement;
import org.aibi.report.render.AxisLayout.Slot;
import org.aibi.report.render.ReportDataInvalidDetails.Reason;
import org.aibi.report.render.ReportResult.Style;
import org.aibi.report.template.Axis;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.CellStyle;
import org.aibi.report.template.ReportTemplate.ColumnWidth;
import org.aibi.report.template.ReportTemplate.Detail;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.HeaderRows;
import org.aibi.report.template.ReportTemplate.Page;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.TemplateParser;

/**
 * Lays a report out in both directions (CR-008 §3.3, §3.4, 架构 §2.15.5): {@link AxisLayout} gives the rows and the columns
 * of every cell, and a cell appears once for each of its row copies in each of its column copies.
 *
 * <p>The size is known before any cell of the result is made, so what is too large fails with 422
 * {@code REPORT_TOO_LARGE} first: {@code RESULT_COLUMNS}, then {@code RESULT_CELLS}, then {@code RESULT_TEXT_LENGTH}. Only
 * texts that formulas give count towards the last one as they are calculated, after the values of all other cells.
 */
public final class ReportLayout {

    /** Maximum columns in a rendered report (openapi {@code ReportTooLargeDetails.RESULT_COLUMNS}). */
    public static final int MAX_RESULT_COLUMNS = 200;

    private static final Comparator<ReportResult.Cell> RESULT_ORDER = Comparator
            .comparingInt(ReportResult.Cell::row)
            .thenComparingInt(ReportResult.Cell::column);

    private ReportLayout() {
    }

    /**
     * Lays out a validated template with what its queries returned.
     *
     * @param formulas     of the template, as {@code TemplateValidator} returns them
     * @param rowsBySource by source ID, for every source of {@code plan}
     * @param textValues   by cell ID: the text of each {@code TEXT} cell with {@code parts}
     * @param genericNotices whether the notices leave out sources, fields and values
     * @throws ApiException 422 {@code REPORT_TOO_LARGE}, then 422 {@code REPORT_DATA_INVALID} with
     *                      {@code ValueNotUniqueDetails} for the first cell of the template shown with several values,
     *                      then what the formulas run into: {@code FORMULA_OVERFLOW}, or their texts are too long
     */
    static ReportResult layout(ReportTemplate template, Parents parents, List<CheckedFormula> formulas, QueryPlan plan,
            Map<String, ReportRows> rowsBySource, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, String> textValues, int maxCells, boolean genericNotices, Instant generatedAt) {
        return layout(template, parents, formulas, ReportRowsData.from(plan, rowsBySource), datasets, textValues, maxCells,
                (rows, columns) -> ReportNotices.of(template, plan, rowsBySource, datasets, rows, columns, genericNotices),
                generatedAt);
    }

    /** Without notices. */
    static ReportResult layout(ReportTemplate template, Parents parents, List<CheckedFormula> formulas, LayoutData data,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, String> textValues, int maxCells,
            Instant generatedAt) {
        return layout(template, parents, formulas, data, datasets, textValues, maxCells,
                (rows, columns) -> List.of(), generatedAt);
    }

    /** @param notices from where the rows and the columns went */
    private static ReportResult layout(ReportTemplate template, Parents parents, List<CheckedFormula> formulas,
            LayoutData data, Map<Long, DatasetLookup.Dataset> datasets, Map<String, String> textValues, int maxCells,
            BiFunction<Placement, Placement, List<ReportResult.Notice>> notices, Instant generatedAt) {
        Objects.requireNonNull(generatedAt, "generatedAt");
        if (maxCells < 1) {
            throw new IllegalArgumentException("maxCells must be >= 1");
        }

        Map<Axis, AxisLayout> axes = AxisLayout.of(template, parents);
        int columnCount = axes.get(Axis.COLUMNS).measure(data, MAX_RESULT_COLUMNS,
                () -> ReportTooLargeDetails.exception(Limit.RESULT_COLUMNS, MAX_RESULT_COLUMNS,
                        "报表结果超过 " + MAX_RESULT_COLUMNS + " 列上限，请缩小范围"));
        // Rows × columns stays within maxCells exactly when the rows stay within the quotient; nothing can overflow.
        int rowCount = axes.get(Axis.ROWS).measure(data, maxCells / columnCount,
                () -> ReportTooLargeDetails.exception(Limit.RESULT_CELLS, maxCells,
                        "报表结果超过 " + maxCells + " 格上限，请缩小筛选范围"));
        Placement columns = axes.get(Axis.COLUMNS).place(data, columnCount);
        Placement rows = axes.get(Axis.ROWS).place(data, rowCount);

        ResultTextBudget texts = new ResultTextBudget();
        checkTextLength(template, rows, columns, textValues, texts);

        Map<String, Style> cellStyles = resolveCellStyles(template, formulas, datasets);
        Map<Style, Integer> styles = new LinkedHashMap<>();
        List<ReportResult.Cell> cells = new ArrayList<>();
        Set<String> referred = FormulaEvaluator.referredCells(formulas, parents);
        Map<String, Object[][]> referredValues = new HashMap<>(referred.size() * 2);
        List<Cell> byPosition = template.cells().stream().filter(cell -> !(cell.content() instanceof Formula))
                .sorted(Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column)).toList();
        for (Cell cell : byPosition) {
            List<Slot> rowSlots = rows.slotsOf(cell.id());
            List<Slot> columnSlots = columns.slotsOf(cell.id());
            Object[][] values = new Object[rowSlots.size()][columnSlots.size()];
            for (int row = 0; row < values.length; row++) {
                for (int column = 0; column < values[row].length; column++) {
                    values[row][column] = evaluate(cell, rowSlots.get(row), columnSlots.get(column), data, textValues);
                }
            }
            addCells(cells, rowSlots, columnSlots, values, styles, cellStyles.get(cell.id()));
            if (referred.contains(cell.id())) {
                referredValues.put(cell.id(), values);
            }
        }
        calculate(formulas, parents, rows, columns, referredValues, texts).forEach((cellId, values) ->
                addCells(cells, rows.slotsOf(cellId), columns.slotsOf(cellId), values, styles, cellStyles.get(cellId)));
        cells.sort(RESULT_ORDER);
        return new ReportResult(rowCount, columnCount, columnWidths(template, columns), page(template, parents, rows), cells,
                List.copyOf(styles.keySet()), notices.apply(rows, columns), generatedAt);
    }

    private static ReportResult.Page page(ReportTemplate template, Parents parents, Placement rows) {
        Page page = template.page();
        ReportResult.Page defaults = ReportResult.Page.DEFAULT;
        ReportTemplate.Margins margins = page == null ? null : page.margins();
        boolean gridLines = template.cells().stream().noneMatch(c -> c.style() != null && c.style().borders() != null);
        return new ReportResult.Page(page == null || page.paper() == null ? defaults.paper() : page.paper(),
                page == null || page.orientation() == null ? defaults.orientation() : page.orientation(),
                margins == null ? defaults.margins()
                        : new ReportResult.Margins(margins.top(), margins.right(), margins.bottom(), margins.left()),
                headerRows(template, parents, rows), gridLines);
    }

    private static ReportResult.HeaderRows headerRows(ReportTemplate template, Parents parents, Placement rows) {
        HeaderRows header = template.page() == null ? null : template.page().headerRows();
        if (header == null || header.mode() == HeaderRows.Mode.AUTO) {
            int last = parents.blocks(Axis.ROWS).stream().mapToInt(Parents.Block::first).min().orElse(1) - 1;
            if (last < 1 || last > HeaderRows.MAX_ROWS) {
                return null;
            }
            HeaderRows automatic = new HeaderRows(HeaderRows.Mode.ROWS, 1, last);
            return template.cells().stream().anyMatch(automatic::cuts) ? null : new ReportResult.HeaderRows(1, last);
        }
        if (header.mode() == HeaderRows.Mode.NONE) {
            return null;
        }
        // Step 7 rules out expanding blocks in the header, so only preceding rows can shift it.
        for (int i = 0; i < rows.size(); i++) {
            if (rows.templateLines()[i] == header.from()) {
                return new ReportResult.HeaderRows(i + 1, i + 1 + header.to() - header.from());
            }
        }
        throw new IllegalStateException("missing static header row");
    }

    /** @param values for each of the row and the column slots */
    private static void addCells(List<ReportResult.Cell> cells, List<Slot> rowSlots, List<Slot> columnSlots,
            Object[][] values, Map<Style, Integer> styles, Style cellStyle) {
        for (int row = 0; row < values.length; row++) {
            for (int column = 0; column < values[row].length; column++) {
                Slot rowSlot = rowSlots.get(row);
                Slot columnSlot = columnSlots.get(column);
                int style = styles.computeIfAbsent(cellStyle, ignored -> styles.size());
                cells.add(new ReportResult.Cell(rowSlot.start(), columnSlot.start(), span(rowSlot), span(columnSlot),
                        values[row][column], style));
            }
        }
    }

    /** @param referredValues by cell ID, what the formulas take from the other cells */
    private static Map<String, Object[][]> calculate(List<CheckedFormula> formulas, Parents parents, Placement rows,
            Placement columns, Map<String, Object[][]> referredValues, ResultTextBudget texts) {
        try {
            return FormulaEvaluator.evaluate(formulas, parents,
                    cellId -> new SlotCopies(rows.slotsOf(cellId), columns.slotsOf(cellId), referredValues.get(cellId)),
                    texts::add);
        } catch (FormulaOverflowException e) {
            throw ReportDataInvalidDetails.exception(Reason.FORMULA_OVERFLOW, e.cell().id(), null,
                    TemplateParser.cellName(e.cell().row(), e.cell().column()) + " 的公式结果太大，请检查公式");
        }
    }

    /** @param values {@code null} for a formula */
    private record SlotCopies(List<Slot> rows, List<Slot> columns, Object[][] values) implements CellCopies {

        @Override
        public int count(Axis axis) {
            return slots(axis).size();
        }

        @Override
        public int[] ordinals(Axis axis, int index) {
            return slots(axis).get(index).ordinals();
        }

        @Override
        public Object value(int row, int column) {
            return values[row][column];
        }

        private List<Slot> slots(Axis axis) {
            return axis == Axis.ROWS ? rows : columns;
        }
    }

    private static Integer span(Slot slot) {
        return slot.size() >= 2 ? slot.size() : null;
    }

    /** Every copy of an interpolated text counts, a merged cell once (架构 §2.15.4). */
    private static void checkTextLength(ReportTemplate template, Placement rows, Placement columns,
            Map<String, String> textValues, ResultTextBudget budget) {
        for (Cell cell : template.cells()) {
            if (cell.content() instanceof Text text && !text.parts().isEmpty()) {
                long copies = (long) rows.slotsOf(cell.id()).size() * columns.slotsOf(cell.id()).size();
                budget.add(copies * textOf(cell, text, textValues).length());
            }
        }
    }

    /** {@code null} without any width set, then every column has the default one. */
    private static List<Integer> columnWidths(ReportTemplate template, Placement columns) {
        if (template.columnWidths().isEmpty()) {
            return null;
        }
        Map<Integer, Integer> widthByTemplateColumn = new HashMap<>();
        for (ColumnWidth width : template.columnWidths()) {
            widthByTemplateColumn.put(width.column(), width.width());
        }
        return Arrays.stream(columns.templateLines()).mapToObj(widthByTemplateColumn::get).toList();
    }

    // ---- values ------------------------------------------------------------------------------------

    private static Object evaluate(Cell cell, Slot row, Slot column, LayoutData data, Map<String, String> textValues) {
        return switch (cell.content()) {
            case Text text -> textOf(cell, text, textValues);
            case Group ignored -> {
                int[] numbers = groupNumbers(row, column);
                yield data.groupValue(cell.id(), numbers[numbers.length - 1]);
            }
            case Detail ignored -> data.detailColumnValue(row.detailId(), row.detailRow(), cell.id());
            case Value ignored -> row.detailId() != null
                    ? data.detailColumnValue(row.detailId(), row.detailRow(), cell.id())
                    : data.uniqueValue(cell.id(), groupNumbers(row, column));
            case Aggregate agg -> data.aggregateValue(cell.id(), agg.aggregation(), groupNumbers(row, column));
            case Formula ignored -> throw new IllegalStateException("calculated after all others: " + cell.id());
        };
    }

    /** In the order of the {@code groupKeys} of the queries: the anchors along the rows, then along the columns. */
    private static int[] groupNumbers(Slot row, Slot column) {
        int[] ofRow = row.groupNumbers();
        int[] ofColumn = column.groupNumbers();
        int[] all = Arrays.copyOf(ofRow, ofRow.length + ofColumn.length);
        System.arraycopy(ofColumn, 0, all, ofRow.length, ofColumn.length);
        return all;
    }

    /** @throws IllegalStateException when the text of a cell with {@code parts} was not interpolated: a bug, 500 */
    private static String textOf(Cell cell, Text text, Map<String, String> textValues) {
        if (text.parts().isEmpty()) {
            return text.text();
        }
        String interpolated = textValues.get(cell.id());
        if (interpolated == null) {
            throw new IllegalStateException("Missing interpolated text of cell " + cell.id());
        }
        return interpolated;
    }

    // ---- styles ------------------------------------------------------------------------------------

    private static Map<String, Style> resolveCellStyles(ReportTemplate template, List<CheckedFormula> formulas,
            Map<Long, DatasetLookup.Dataset> datasets) {
        Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource = new HashMap<>(template.sources().size() * 2);
        for (Source source : template.sources()) {
            DatasetLookup.Dataset ds = datasets.get(source.datasetId());
            if (ds != null) {
                Map<Long, DatasetLookup.Field> fieldMap = new HashMap<>(ds.fields().size() * 2);
                for (DatasetLookup.Field f : ds.fields()) {
                    fieldMap.put(f.id(), f);
                }
                fieldsBySource.put(source.id(), fieldMap);
            }
        }
        Map<String, FormulaType> formulaTypes = new HashMap<>(formulas.size() * 2);
        formulas.forEach(formula -> formulaTypes.put(formula.cell().id(), formula.type()));
        Map<String, Style> result = new HashMap<>(template.cells().size() * 2);
        for (Cell cell : template.cells()) {
            result.put(cell.id(), switch (cell.content()) {
                case Text ignored -> style(cell, DataType.STRING, null);
                case Group g -> g.timeGrain() != null
                        ? style(cell, DataType.DATE, g.timeGrain())
                        : style(cell, fieldType(fieldsBySource, g), null);
                case Detail d -> style(cell, fieldType(fieldsBySource, d), null);
                case Value v -> style(cell, fieldType(fieldsBySource, v), null);
                case Aggregate a -> style(cell, a.aggregation().resultType(fieldType(fieldsBySource, a)), null);
                case Formula ignored -> style(cell, formulaTypes.get(cell.id()).dataType(), null);
            });
        }
        return result;
    }

    private static Style style(Cell cell, DataType dataType, TimeGrain timeGrain) {
        CellStyle style = cell.style();
        return style == null ? new Style(dataType, timeGrain)
                : new Style(dataType, timeGrain, style.numberFormat(), style.align(), style.bold(), style.italic(),
                        style.fontSize(), style.color(), style.backgroundColor(), style.borders());
    }

    private static DataType fieldType(Map<String, Map<Long, DatasetLookup.Field>> fieldsBySource, Bound bound) {
        Map<Long, DatasetLookup.Field> fields = fieldsBySource.get(bound.sourceId());
        DatasetLookup.Field field = fields == null ? null : fields.get(bound.fieldId());
        if (field == null) {
            throw new IllegalArgumentException(
                    "Missing field " + bound.fieldId() + " in source " + bound.sourceId());
        }
        return field.dataType();
    }
}
