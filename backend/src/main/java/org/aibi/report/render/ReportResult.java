package org.aibi.report.render;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.aibi.common.type.DataType;
import org.aibi.query.result.RowsSerializer;
import org.aibi.query.result.TimeGrain;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.NumberFormat;
import org.aibi.report.template.ReportTemplate.Orientation;
import org.aibi.report.template.ReportTemplate.Paper;
import org.aibi.report.template.ReportTemplate.TextAlign;

import com.fasterxml.jackson.annotation.JsonInclude;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.ser.std.StdSerializer;

/**
 * Rendered sparse report result (openapi {@code ReportResult}, PRD US-97, 架构 §2.15.5).
 *
 * <p>Numeric values are rounded only when placed into {@link Cell}: up to {@value #MAX_DECIMAL_SCALE} decimal places
 * ({@link RoundingMode#HALF_UP}), trailing zeros stripped, plain notation, and zero written as {@code 0}. Cell values
 * serialize with {@link RowsSerializer#writeCell} so date, date-time, integer and decimal formatting stay identical to
 * chart results.
 */
public record ReportResult(
        int rowCount,
        int columnCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<Integer> columnWidths,
        Page page,
        List<Cell> cells,
        List<Style> styles,
        List<Notice> notices,
        Instant generatedAt) {

    /** Maximum decimal places written to a report result (CR-008 §5.5.6, openapi {@code ReportResultCell.value}). */
    public static final int MAX_DECIMAL_SCALE = 8;

    public ReportResult {
        if (rowCount < 1) {
            throw new IllegalArgumentException("rowCount must be >= 1");
        }
        if (columnCount < 1) {
            throw new IllegalArgumentException("columnCount must be >= 1");
        }
        if (columnWidths != null) {
            if (columnWidths.size() != columnCount) {
                throw new IllegalArgumentException("columnWidths size must equal columnCount");
            }
            columnWidths = Collections.unmodifiableList(new ArrayList<>(columnWidths));
        }
        Objects.requireNonNull(page, "page");
        cells = List.copyOf(cells);
        styles = List.copyOf(styles);
        notices = List.copyOf(notices);
        Objects.requireNonNull(generatedAt, "generatedAt");
    }

    public ReportResult(int rowCount, int columnCount, List<Integer> columnWidths, List<Cell> cells, List<Style> styles,
            List<Notice> notices, Instant generatedAt) {
        this(rowCount, columnCount, columnWidths, Page.DEFAULT, cells, styles, notices, generatedAt);
    }

    public ReportResult(int rowCount, int columnCount, List<Cell> cells, List<Style> styles, List<Notice> notices,
            Instant generatedAt) {
        this(rowCount, columnCount, null, Page.DEFAULT, cells, styles, notices, generatedAt);
    }

    /**
     * Rounds a decimal value for report output (CR-008 §5.5.6, 架构 §2.15.5): at most {@value #MAX_DECIMAL_SCALE}
     * decimal places ({@code HALF_UP}), trailing zeros stripped, never negative zero and never scientific scale.
     * Non-decimal values pass through unchanged.
     */
    public static Object roundValue(Object value) {
        if (!(value instanceof BigDecimal d)) {
            return value;
        }
        BigDecimal rounded = d.scale() > MAX_DECIMAL_SCALE ? d.setScale(MAX_DECIMAL_SCALE, RoundingMode.HALF_UP) : d;
        if (rounded.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal stripped = rounded.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0, RoundingMode.UNNECESSARY) : stripped;
    }

    /** openapi {@code ReportResultPage}; {@code headerRows} is {@code null} when no rows repeat. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Page(Paper paper, Orientation orientation, Margins margins, HeaderRows headerRows,
            boolean gridLines) {

        static final Page DEFAULT = new Page(Paper.A4, Orientation.LANDSCAPE, new Margins(10, 10, 15, 10), null, true);

        public Page {
            Objects.requireNonNull(paper, "paper");
            Objects.requireNonNull(orientation, "orientation");
            Objects.requireNonNull(margins, "margins");
        }
    }

    /** openapi {@code ReportPageMargins}, in millimetres. */
    public record Margins(int top, int right, int bottom, int left) {
    }

    /** Rows of the result, not of the template, both inclusive. */
    public record HeaderRows(int from, int to) {
    }

    /** openapi {@code ReportResultCell}. {@code value} is always serialized, including {@code null}. */
    public record Cell(
            int row,
            int column,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer rowSpan,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer columnSpan,
            @JsonSerialize(using = CellValueSerializer.class) Object value,
            int style) {

        public Cell {
            if (row < 1 || column < 1) {
                throw new IllegalArgumentException("row and column must be >= 1");
            }
            if (rowSpan != null && rowSpan < 2) {
                throw new IllegalArgumentException("rowSpan must be null or >= 2");
            }
            if (columnSpan != null && columnSpan < 2) {
                throw new IllegalArgumentException("columnSpan must be null or >= 2");
            }
            if (style < 0) {
                throw new IllegalArgumentException("style must be >= 0");
            }
            value = roundValue(value);
        }
    }

    /** openapi {@code ReportResultStyle}; {@code bold} and {@code italic} are {@code true} or {@code null}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Style(
            DataType dataType,
            TimeGrain timeGrain,
            NumberFormat numberFormat,
            TextAlign align,
            Boolean bold,
            Boolean italic,
            Integer fontSize,
            String color,
            String backgroundColor,
            Borders borders) {

        public Style {
            Objects.requireNonNull(dataType, "dataType");
        }

        public Style(DataType dataType, TimeGrain timeGrain, NumberFormat numberFormat, TextAlign align) {
            this(dataType, timeGrain, numberFormat, align, null, null, null, null, null, null);
        }

        public Style(DataType dataType, TimeGrain timeGrain) {
            this(dataType, timeGrain, null, null);
        }
    }

    /** openapi {@code ReportNotice}. */
    public record Notice(String code, String message) {

        public Notice {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    /** Writes a non-null cell value via {@link RowsSerializer#writeCell}; Jackson writes {@code null} directly. */
    static final class CellValueSerializer extends StdSerializer<Object> {

        CellValueSerializer() {
            super(Object.class);
        }

        @Override
        public void serialize(Object value, JsonGenerator gen, SerializationContext ctxt) {
            RowsSerializer.writeCell(value, gen);
        }
    }
}
