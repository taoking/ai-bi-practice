package org.aibi.report.template;

import java.io.OutputStream;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import org.aibi.query.spec.SortDirection;
import org.aibi.report.formula.FormulaParser;
import org.aibi.report.template.ReportTemplate.Border;
import org.aibi.report.template.ReportTemplate.Borders;
import org.aibi.report.template.ReportTemplate.Condition;
import org.aibi.report.template.ReportTemplate.ConditionStyle;
import org.aibi.report.template.ReportTemplate.HeaderRows;
import org.aibi.report.template.ReportTemplate.Page;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.ParameterValueType;
import org.aibi.report.template.ReportTooLargeDetails.Limit;

import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The form a template is stored in (数据模型 §3.15): defaults written out, parameter and source names and formulas trimmed,
 * cells by row and column, links by cell ID, colors in upper case. Conditions keep their order, which matters. Default
 * parents stay {@code AUTO}, they change with the template. Empty lists are filled in by the parser already. What came
 * after Sprint 1 is left out where it says nothing, see {@link ReportTemplate}.
 */
public final class TemplateNormalizer {

    /** Bytes of the normal form as compact JSON (openapi {@code TEMPLATE_BYTES}). */
    public static final int MAX_BYTES = 512 * 1024;

    /** jsonb writes numbers out without an exponent; counted the same way, or a stored template could be over the limit. */
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .build();

    private TemplateNormalizer() {
    }

    /**
     * @param template from {@link TemplateParser#parse}
     * @throws org.aibi.common.error.ApiException 422 {@code REPORT_TOO_LARGE} when the normal form is over 512 KB
     */
    public static ReportTemplate normalize(ReportTemplate template) {
        List<Parameter> parameters = template.parameters().stream()
                .map(TemplateNormalizer::normalizeParameter)
                .toList();
        List<ReportTemplate.Source> sources = template.sources().stream()
                .map(source -> new ReportTemplate.Source(source.id(), source.name().strip(), source.datasetId(),
                        source.filters(), source.links().stream()
                                .sorted(Comparator.comparing(ReportTemplate.SourceLink::cellId)).toList()))
                .toList();
        List<ReportTemplate.Cell> cells = template.cells().stream()
                .map(TemplateNormalizer::normalize)
                .sorted(Comparator.comparingInt(ReportTemplate.Cell::row)
                        .thenComparingInt(ReportTemplate.Cell::column))
                .toList();
        List<ReportTemplate.ColumnWidth> columnWidths = template.columnWidths().stream()
                .sorted(Comparator.comparingInt(ReportTemplate.ColumnWidth::column))
                .toList();
        ReportTemplate normalized = new ReportTemplate(template.templateVersion(), template.rowCount(),
                template.columnCount(), parameters, columnWidths, sources, cells, normalize(template.page()));
        if (bytes(normalized) > MAX_BYTES) {
            throw ReportTooLargeDetails.exception(Limit.TEMPLATE_BYTES, MAX_BYTES,
                    "报表模板超过 512 KB，请减少格子、文字或筛选值");
        }
        return normalized;
    }

    private static Parameter normalizeParameter(Parameter param) {
        ParameterValueType valueType = param.valueType();
        if (valueType == null && param.optionSource() == null
                && (param.type() == ParameterType.SINGLE_SELECT || param.type() == ParameterType.MULTI_SELECT)) {
            valueType = ParameterValueType.STRING;
        }
        return new Parameter(param.id(), param.name().strip(), param.type(), valueType, param.required(),
                param.optionSource(), param.defaultValue());
    }

    private static ReportTemplate.Cell normalize(ReportTemplate.Cell cell) {
        ReportTemplate.Parent leftParent = cell.leftParent() == null ? ReportTemplate.Parent.AUTO : cell.leftParent();
        ReportTemplate.Parent upParent = ReportTemplate.Parent.AUTO.equals(cell.upParent()) ? null : cell.upParent();
        ReportTemplate.Content content = cell.content();
        if (content instanceof ReportTemplate.Group group && group.direction() == null) {
            content = new ReportTemplate.Group(group.sourceId(), group.fieldId(), group.timeGrain(), SortDirection.ASC);
        } else if (content instanceof ReportTemplate.Formula formula) {
            content = new ReportTemplate.Formula(FormulaParser.strip(formula.expression()));
        }
        return new ReportTemplate.Cell(cell.id(), cell.row(), cell.column(), normalizeSpan(cell.rowSpan()),
                normalizeSpan(cell.columnSpan()), cell.expand(), leftParent, upParent, normalize(cell.style()),
                cell.conditions().stream().map(TemplateNormalizer::normalize).toList(), content);
    }

    private static Integer normalizeSpan(Integer span) {
        return span == null || span == 1 ? null : span;
    }

    private static ReportTemplate.CellStyle normalize(ReportTemplate.CellStyle style) {
        if (style == null) {
            return null;
        }
        ReportTemplate.NumberFormat format = style.numberFormat();
        if (format != null && format.type() == ReportTemplate.NumberFormatType.AUTO) {
            format = null;
        }
        Boolean bold = Boolean.TRUE.equals(style.bold()) ? true : null;
        Boolean italic = Boolean.TRUE.equals(style.italic()) ? true : null;
        Borders borders = normalize(style.borders());
        if (format == null && style.align() == null && bold == null && italic == null && style.fontSize() == null
                && style.color() == null && style.backgroundColor() == null && borders == null) {
            return null;
        }
        return new ReportTemplate.CellStyle(format, style.align(), bold, italic, style.fontSize(), color(style.color()),
                color(style.backgroundColor()), borders);
    }

    private static Condition normalize(Condition condition) {
        ConditionStyle style = condition.style();
        return new Condition(condition.operator(), condition.values(),
                new ConditionStyle(color(style.color()), color(style.backgroundColor()), style.bold()));
    }

    private static String color(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static Border normalize(Border border) {
        return border == null ? null
                : new Border(border.style(), border.color() == null ? "#000000" : color(border.color()));
    }

    private static Borders normalize(Borders b) {
        if (b == null || (b.top() == null && b.right() == null && b.bottom() == null && b.left() == null)) {
            return null;
        }
        return new Borders(normalize(b.top()), normalize(b.right()), normalize(b.bottom()), normalize(b.left()));
    }

    private static Page normalize(Page page) {
        if (page == null) {
            return null;
        }
        HeaderRows rows = page.headerRows();
        if (rows != null && rows.mode() == HeaderRows.Mode.AUTO) {
            rows = null;
        }
        return rows == null && page.paper() == null && page.orientation() == null && page.margins() == null ? null
                : new Page(page.paper(), page.orientation(), page.margins(), rows);
    }

    /** Compared with {@link #MAX_BYTES}. */
    public static long bytes(ReportTemplate template) {
        // Counted without keeping them: written out, 1e300 has 301 digits.
        CountingStream out = new CountingStream();
        JSON.writeValue(out, template);
        return out.count;
    }

    private static final class CountingStream extends OutputStream {

        private long count;

        @Override
        public void write(int b) {
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) {
            count += len;
        }
    }
}
