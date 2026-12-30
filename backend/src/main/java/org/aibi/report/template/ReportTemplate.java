package org.aibi.report.template;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.aibi.query.result.Aggregation;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * openapi {@code ReportTemplate}. Read from JSON by {@link TemplateParser} only, never by binding: Jackson would ignore
 * unknown fields. Written by Jackson, in the normal form of {@link TemplateNormalizer} (数据模型 §3.15).
 *
 * <p>Straight from the parser the cells are in the order sent, and what may be left out is {@code null}; after
 * normalizing only {@link Cell#expand()}, {@link Cell#rowSpan()}, {@link Cell#columnSpan()}, {@link Cell#upParent()},
 * {@link #page()} and its fields, {@link Cell#style()} and what is in it, {@link Parent#cellId()}, {@link Group#timeGrain()},
 * {@link Parameter#valueType()} (before step 4 inference), {@link Parameter#optionSource()},
 * {@link Parameter#defaultValue()}, {@link Filter#parameterId()} and {@link Filter#dateOffset()} may be.
 *
 * <p>What came after Sprint 1 is not written when unused (empty {@code parameters}, {@code columnWidths},
 * {@link Text#parts()}, {@link Source#links()} and {@link Cell#conditions()}; spans of 1; an {@code AUTO} up parent; a
 * style that changes nothing), so a template without them reads as it did then: a client that does not know a key opens
 * the template read-only (架构 §3.7).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ReportTemplate(int templateVersion, int rowCount, int columnCount,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Parameter> parameters,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ColumnWidth> columnWidths, List<Source> sources,
        List<Cell> cells, Page page) {

    public static final int VERSION = 1;

    public ReportTemplate {
        parameters = parameters == null ? List.of() : List.copyOf(parameters);
        columnWidths = columnWidths == null ? List.of() : List.copyOf(columnWidths);
        sources = List.copyOf(sources);
        cells = List.copyOf(cells);
    }

    public ReportTemplate(int templateVersion, int rowCount, int columnCount, List<Source> sources, List<Cell> cells) {
        this(templateVersion, rowCount, columnCount, List.of(), List.of(), sources, cells);
    }

    public ReportTemplate(int templateVersion, int rowCount, int columnCount, List<Parameter> parameters,
            List<ColumnWidth> columnWidths, List<Source> sources, List<Cell> cells) {
        this(templateVersion, rowCount, columnCount, parameters, columnWidths, sources, cells, null);
    }

    /** openapi {@code ReportPageSettings}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(Paper paper, Orientation orientation, Margins margins, HeaderRows headerRows) {
    }

    public record Margins(int top, int right, int bottom, int left) {
    }

    /** Inclusive template rows, set only for ROWS. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record HeaderRows(Mode mode, Integer from, Integer to) {
        public enum Mode { AUTO, NONE, ROWS }

        public static final int MAX_ROWS = 10;

        public boolean cuts(Cell cell) {
            return mode == Mode.ROWS && cell.row() <= to && cell.lastRow() >= from
                    && (cell.row() < from || cell.lastRow() > to);
        }
    }

    /** openapi {@code ReportColumnWidth}, in pixels. */
    public record ColumnWidth(int column, int width) {

        public static final int MIN_WIDTH = 40;
        public static final int MAX_WIDTH = 800;
    }

    /** openapi {@code ReportParameterType}. */
    public enum ParameterType { SINGLE_SELECT, MULTI_SELECT, DATE_RANGE, MONTH }

    /** openapi {@code ReportParameterValueType}. */
    public enum ParameterValueType { STRING, INTEGER, DECIMAL, BOOLEAN }

    /** openapi {@code ReportRelativePreset}. */
    public enum RelativePreset {
        TODAY, YESTERDAY, THIS_MONTH, LAST_MONTH, THIS_YEAR, LAST_YEAR, LAST_7_DAYS, LAST_30_DAYS
    }

    /** openapi {@code ReportParameterDefault}. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "mode")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = FixedDefault.class, name = "FIXED"),
            @JsonSubTypes.Type(value = RelativeDefault.class, name = "RELATIVE")})
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public sealed interface ParameterDefault {
    }

    /**
     * openapi {@code ReportFixedParameterDefault}.
     *
     * @param value scalar ({@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean}) or list of cells (may
     *              contain {@code null} for open-ended {@code DATE_RANGE})
     */
    public record FixedDefault(Object value) implements ParameterDefault {

        public FixedDefault {
            Objects.requireNonNull(value, "value");
            if (value instanceof List<?> list) {
                value = Collections.unmodifiableList(new ArrayList<>(list));
            }
        }

        /** Leaves the fixed value out: user values must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "FixedDefault[***]";
        }
    }

    /** openapi {@code ReportRelativeParameterDefault}. */
    public record RelativeDefault(RelativePreset preset) implements ParameterDefault {

        public RelativeDefault {
            Objects.requireNonNull(preset, "preset");
        }
    }

    /** openapi {@code ReportParameterOptionSource}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OptionSource(long datasetId, long fieldId) {
    }

    /** openapi {@code ReportParameter}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Parameter(
            String id,
            String name,
            ParameterType type,
            ParameterValueType valueType,
            boolean required,
            OptionSource optionSource,
            ParameterDefault defaultValue) {

        public Parameter {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
        }

        /** Leaves default values out: they must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "Parameter[id=" + id + ", type=" + type + ", valueType=" + valueType + ", required=" + required
                    + ", hasOptions=" + (optionSource != null) + "]";
        }
    }

    /** openapi {@code ReportDateOffset.unit}. */
    public enum DateOffsetUnit { DAY, MONTH, YEAR }

    /** openapi {@code ReportDateOffset}. */
    public record DateOffset(DateOffsetUnit unit, int amount) {

        public static final int MIN_AMOUNT = -3660;
        public static final int MAX_AMOUNT = 3660;

        public DateOffset {
            Objects.requireNonNull(unit, "unit");
        }
    }

    /** openapi {@code ReportSource}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(String id, String name, long datasetId, List<Filter> filters,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SourceLink> links) {

        public Source {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            filters = List.copyOf(filters);
            links = links == null ? List.of() : List.copyOf(links);
        }

        public Source(String id, String name, long datasetId, List<Filter> filters) {
            this(id, name, datasetId, filters, List.of());
        }

        /** The link to a {@code GROUP} cell of another source, or {@code null} without one. */
        public SourceLink linkTo(String cellId) {
            for (SourceLink link : links) {
                if (link.cellId().equals(cellId)) {
                    return link;
                }
            }
            return null;
        }
    }

    /**
     * openapi {@code ReportSourceLink}: the value of {@code fieldId} is that of the {@code GROUP} cell.
     *
     * @param fieldId of the source with the link
     * @param cellId  of another source
     */
    public record SourceLink(long fieldId, String cellId) {

        public SourceLink {
            Objects.requireNonNull(cellId, "cellId");
        }
    }

    /**
     * openapi {@code ReportFilter}.
     *
     * @param values each a {@code String}, {@code Long}, {@code BigDecimal} or {@code Boolean}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Filter(long fieldId, FilterOperator operator, List<Object> values, String parameterId,
            DateOffset dateOffset) {

        public Filter {
            Objects.requireNonNull(operator, "operator");
            values = values == null ? List.of() : List.copyOf(values);
        }

        public Filter(long fieldId, FilterOperator operator, List<Object> values) {
            this(fieldId, operator, values, null, null);
        }

        /** Leaves the values out: they must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "Filter[fieldId=" + fieldId + ", operator=" + operator + ", values=" + values.size()
                    + ", parameterId=" + parameterId + "]";
        }
    }

    /**
     * openapi {@code ReportCell}.
     *
     * @param rowSpan    {@code null} means 1, as does {@code columnSpan}
     * @param expand     {@code null} for a cell that does not expand
     * @param leftParent {@code null} means {@code AUTO}, as does {@code upParent}
     * @param style      {@code null} when nothing is set
     * @param conditions the first one that is met counts
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Cell(String id, int row, int column, Integer rowSpan, Integer columnSpan, Expand expand,
            Parent leftParent, Parent upParent, CellStyle style,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Condition> conditions, Content content) {

        public Cell {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(content, "content");
            conditions = conditions == null ? List.of() : List.copyOf(conditions);
        }

        /** Without conditions. */
        public Cell(String id, int row, int column, Integer rowSpan, Integer columnSpan, Expand expand,
                Parent leftParent, Parent upParent, CellStyle style, Content content) {
            this(id, row, column, rowSpan, columnSpan, expand, leftParent, upParent, style, List.of(), content);
        }

        /** One row and column, {@code AUTO} up parent, no style. */
        public Cell(String id, int row, int column, Expand expand, Parent leftParent, Content content) {
            this(id, row, column, null, null, expand, leftParent, null, null, content);
        }

        /** Inclusive. */
        public int lastRow() {
            return row + (rowSpan == null ? 1 : rowSpan) - 1;
        }

        /** Inclusive. */
        public int lastColumn() {
            return column + (columnSpan == null ? 1 : columnSpan) - 1;
        }

        /** Merged by the user: takes more than one template row or column. */
        public boolean manuallyMerged() {
            return lastRow() > row || lastColumn() > column;
        }
    }

    public enum Expand { DOWN, RIGHT }

    /** openapi {@code ReportCellStyle}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CellStyle(NumberFormat numberFormat, TextAlign align, Boolean bold, Boolean italic, Integer fontSize,
            String color, String backgroundColor, Borders borders) {

        public CellStyle(NumberFormat numberFormat, TextAlign align) {
            this(numberFormat, align, null, null, null, null, null, null);
        }
    }

    /**
     * openapi {@code ReportCondition}: what a copy of the cell looks like when its own value meets it.
     *
     * @param values each a {@code BigDecimal} or a {@code String}
     */
    public record Condition(ConditionOperator operator,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Object> values, ConditionStyle style) {

        /** Of one cell. */
        public static final int MAX_PER_CELL = 5;
        public static final int MAX_PER_TEMPLATE = 500;

        public Condition {
            Objects.requireNonNull(operator, "operator");
            Objects.requireNonNull(style, "style");
            values = values == null ? List.of() : List.copyOf(values);
        }

        /** Leaves the values out: they must not reach a log (架构 §2.10). */
        @Override
        public String toString() {
            return "Condition[operator=" + operator + ", values=" + values.size() + ", style=" + style + "]";
        }
    }

    /** openapi {@code ReportConditionOperator}. */
    public enum ConditionOperator {
        GT("大于", 1, true, false),
        GTE("大于等于", 1, true, false),
        LT("小于", 1, true, false),
        LTE("小于等于", 1, true, false),
        EQ("等于", 1, true, true),
        NE("不等于", 1, true, true),
        BETWEEN("介于", 2, true, false),
        CONTAINS("包含", 1, false, true),
        NOT_CONTAINS("不包含", 1, false, true),
        IS_EMPTY("为空", 0, true, true),
        IS_NOT_EMPTY("不为空", 0, true, true);

        private final String label;
        private final int valueCount;
        private final boolean forNumbers;
        private final boolean forTexts;

        ConditionOperator(String label, int valueCount, boolean forNumbers, boolean forTexts) {
            this.label = label;
            this.valueCount = valueCount;
            this.forNumbers = forNumbers;
            this.forTexts = forTexts;
        }

        /** As in the user interface. */
        public String label() {
            return label;
        }

        /** How many values it takes, no fewer and no more. */
        public int valueCount() {
            return valueCount;
        }

        public boolean isForNumbers() {
            return forNumbers;
        }

        public boolean isForTexts() {
            return forTexts;
        }
    }

    /** openapi {@code ReportConditionStyle}; {@code null} leaves what the cell has. At least one is set. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ConditionStyle(String color, String backgroundColor, Boolean bold) {
    }

    /** openapi {@code ReportNumberFormatType}. */
    public enum NumberFormatType { AUTO, INTEGER, DECIMAL, PERCENT }

    /** openapi {@code ReportNumberFormat}; {@code null} means the default of the type. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NumberFormat(NumberFormatType type, Integer decimals, Boolean grouping) {

        public static final int MAX_DECIMALS = 8;

        public NumberFormat {
            Objects.requireNonNull(type, "type");
        }
    }

    /** openapi {@code ReportTextAlign}. */
    public enum TextAlign { LEFT, CENTER, RIGHT }

    /** openapi {@code ReportBorders}; {@code null} means no border on that side. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Borders(Border top, Border right, Border bottom, Border left) {
    }

    /** openapi {@code ReportBorder}; {@code color} is {@code #RRGGBB}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Border(BorderStyle style, String color) {

        public Border {
            Objects.requireNonNull(style, "style");
        }
    }

    /** openapi {@code ReportBorder.style}. */
    public enum BorderStyle { THIN, MEDIUM, THICK }

    /** openapi {@code ReportPaper}. */
    public enum Paper { A3, A4, A5, LETTER }

    /** openapi {@code ReportOrientation}. */
    public enum Orientation { PORTRAIT, LANDSCAPE }

    /** openapi {@code ReportParent}; {@code cellId} is set exactly for {@link Mode#CELL}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Parent(Mode mode, String cellId) {

        public enum Mode { AUTO, NONE, CELL }

        public static final Parent AUTO = new Parent(Mode.AUTO, null);

        public Parent {
            if ((mode == Mode.CELL) != (cellId != null)) {
                throw new IllegalArgumentException("a cell ID exactly for CELL");
            }
        }
    }

    /** openapi {@code ReportCellContent}. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = Text.class, name = "TEXT"),
            @JsonSubTypes.Type(value = Group.class, name = "GROUP"),
            @JsonSubTypes.Type(value = Detail.class, name = "DETAIL"),
            @JsonSubTypes.Type(value = Value.class, name = "VALUE"),
            @JsonSubTypes.Type(value = Aggregate.class, name = "AGGREGATE"),
            @JsonSubTypes.Type(value = Formula.class, name = "FORMULA")})
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public sealed interface Content {
    }

    /** Content that takes its value from a field of a source: everything but {@link Text} and {@link Formula}. */
    public sealed interface Bound extends Content {

        String sourceId();

        long fieldId();
    }

    /** openapi {@code ReportTextPart}. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = LiteralPart.class, name = "LITERAL"),
            @JsonSubTypes.Type(value = ParameterPart.class, name = "PARAMETER")})
    public sealed interface TextPart {
    }

    /** openapi {@code ReportTextLiteralPart}. */
    public record LiteralPart(String text) implements TextPart {

        public LiteralPart {
            Objects.requireNonNull(text, "text");
        }
    }

    /** openapi {@code ReportTextParameterPart}. */
    public record ParameterPart(String parameterId) implements TextPart {

        public ParameterPart {
            Objects.requireNonNull(parameterId, "parameterId");
        }
    }

    /** openapi {@code ReportTextContent}. */
    public record Text(String text, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<TextPart> parts)
            implements Content {

        public Text {
            Objects.requireNonNull(text, "text");
            parts = parts == null ? List.of() : List.copyOf(parts);
        }

        public Text(String text) {
            this(text, List.of());
        }
    }

    /** {@code timeGrain} is {@code null} when none was chosen. */
    public record Group(String sourceId, long fieldId, TimeGrain timeGrain, SortDirection direction) implements Bound {
    }

    public record Detail(String sourceId, long fieldId, List<Sort> sorts) implements Bound {

        public Detail {
            sorts = List.copyOf(sorts);
        }
    }

    public record Value(String sourceId, long fieldId) implements Bound {
    }

    public record Aggregate(String sourceId, long fieldId, Aggregation aggregation) implements Bound {
    }

    /**
     * openapi {@code ReportFormulaContent}.
     *
     * @param expression as stored, with {@code {cell ID}} for a reference; read by {@code report.formula.FormulaParser}
     */
    public record Formula(String expression) implements Content {

        public Formula {
            Objects.requireNonNull(expression, "expression");
        }

        /** Leaves the formula out: it may hold business data, which must not reach a log (架构 §2.15.11). */
        @Override
        public String toString() {
            return "Formula[***]";
        }
    }

    /** openapi {@code ReportDetailSort}. */
    public record Sort(long fieldId, SortDirection direction) {
    }
}
