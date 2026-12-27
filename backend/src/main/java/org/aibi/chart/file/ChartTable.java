package org.aibi.chart.file;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.export.TabularCell;
import org.aibi.export.TabularCellStyle;
import org.aibi.export.TabularMerge;
import org.aibi.export.TabularSheet;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;
import org.aibi.query.spec.ChartType;

/** One sparse sheet, shared by the flat layout and the pivot layout. Coordinates start at 1. */
final class ChartTable {

    private static final DateTimeFormatter FETCHED_AT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss'（'VV'，UTC'xxx'）'");
    private static final DateTimeFormatter DATETIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    private final List<TabularCell> cells = new ArrayList<>();
    private final List<TabularMerge> merges = new ArrayList<>();
    private int shortened;
    private int rows;
    private int columns;

    static TabularSheet sheet(ChartSnapshot chart, QueryResult result, ZonedDateTime fetchedAt, List<String> notes) {
        ChartTable table = new ChartTable();
        boolean pivot = chart.chartType() == ChartType.PIVOT;
        if (pivot && result.rowCount() > 0) {
            new PivotGrid(table, result).write(chart.spec().at("/options/showColumnTotals").asBoolean(true));
        } else {
            table.flat(result);
        }

        List<String> footer = new ArrayList<>();
        footer.add("取数时间：" + FETCHED_AT.format(fetchedAt));
        notes.forEach(note -> footer.add(table.shorten(note)));
        if (result.truncated()) {
            footer.add("只包含前 " + result.rowCount() + (pivot ? " 个组合；小计和总计按全部数据计算" : " 行"));
        }
        if (result.rowCount() == 0) {
            footer.add(pivot && result.truncated() ? "行数上限太小，一行都没有取全" : "没有数据");
        }
        if (table.shortened > 0) {
            footer.add("有 " + table.shortened + " 个单元格的文字超过 32,767 个字符，已截短");
        }
        return new TabularSheet(chart.name(), table.rows, table.columns, null, table.cells, table.merges, footer);
    }

    private void flat(QueryResult result) {
        size(result.rowCount() + 1, result.columns().size());
        for (int i = 0; i < columns; i++) {
            header(1, i + 1, result.columns().get(i));
        }
        int row = 2;
        for (List<Object> values : result.rows()) {
            for (int i = 0; i < columns; i++) {
                value(row, i + 1, result.columns().get(i), values.get(i), false);
            }
            row++;
        }
    }

    void size(int height, int width) {
        rows = height;
        columns = width;
    }

    void merge(int row, int column, int height, int width) {
        if (height > 1 || width > 1) {
            merges.add(TabularMerge.ofSpan(row, column, height, width));
        }
    }

    void header(int row, int column, ResultColumn field) {
        String label = field.label();
        if (field.aggregation() != null) {
            String aggregation = switch (field.aggregation()) {
                case SUM -> "求和";
                case AVG -> "平均值";
                case MIN -> "最小值";
                case MAX -> "最大值";
                case COUNT -> "计数";
                case COUNT_DISTINCT -> "去重计数";
            };
            label += "（" + aggregation + "）";
        }
        text(row, column, label, true);
    }

    void text(int row, int column, String label, boolean bold) {
        add(row, column, shorten(label), DataType.STRING, bold);
    }

    void value(int row, int column, ResultColumn field, Object raw, boolean bold) {
        Object value = display(field, raw);
        if (value instanceof String text) {
            text(row, column, text, bold);
        } else if (value != null) {
            add(row, column, value, field.dataType(), bold);
        }
    }

    private void add(int row, int column, Object value, DataType type, boolean bold) {
        cells.add(new TabularCell(row, column, value,
                new TabularCellStyle(type, null, null, null, bold, false, null, null, null, null)));
    }

    private String shorten(String text) {
        int end = ExcelExporter.MAX_CELL_TEXT_LENGTH;
        if (text.length() <= end) {
            return text;
        }
        shortened++;
        return text.substring(0, Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end);
    }

    /** A subtotal combines the page's formatted dimension value with a suffix. */
    static String groupName(ResultColumn field, Object raw) {
        Object value = display(field, raw);
        return switch (value) {
            case null -> "—";
            case LocalDateTime dateTime -> DATETIME.format(dateTime);
            case BigDecimal decimal -> decimal.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
            default -> value.toString();
        };
    }

    private static Object display(ResultColumn field, Object value) {
        if (field.dataType() == DataType.UNKNOWN) {
            return "[不支持的类型]";
        }
        if (value instanceof Boolean flag) {
            return flag ? "是" : "否";
        }
        if (value != null && field.timeGrain() != null) {
            LocalDate date = value instanceof LocalDateTime time ? time.toLocalDate() : (LocalDate) value;
            return switch (field.timeGrain()) {
                case DAY -> date.toString();
                case WEEK -> date + " 周";
                case MONTH -> java.time.YearMonth.from(date).toString();
                case QUARTER -> date.getYear() + " Q" + ((date.getMonthValue() - 1) / 3 + 1);
                case YEAR -> java.time.Year.from(date).toString();
            };
        }
        return value;
    }
}
