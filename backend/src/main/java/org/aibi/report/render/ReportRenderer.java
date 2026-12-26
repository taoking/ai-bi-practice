package org.aibi.report.render;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.ReportProperties;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.TemplateParser;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Renders a validated report template: acquires {@link ReportSlots}, runs each source's {@link QueryPlan} through
 * {@link QueryService#runReport}, enriches {@code REPORT_DATA_INVALID} / {@code REPORT_TOO_LARGE} with source and cell
 * details, and lays out the result via {@link VerticalLayout} (架构 §2.15.4～§2.15.6).
 */
@Component
public class ReportRenderer {

    private final QueryService queryService;
    private final ReportSlots slots;
    private final ReportProperties properties;
    private final Clock clock;

    public ReportRenderer(QueryService queryService, ReportSlots slots, ReportProperties properties, Clock clock) {
        this.queryService = queryService;
        this.slots = slots;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Executes queries and lays out a template that has already passed steps 1～7.
     *
     * @param genericErrors passed to {@code ReportQuery}; when {@code true}, database and stored-SQL errors are
     *                      rendered as for a VIEWER
     */
    public ReportResult render(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            QueryContext ctx, boolean genericErrors) {
        return render(template, parents, datasets, null, ctx, genericErrors);
    }

    /**
     * Resolves parameters, executes queries and lays out a template that has already passed steps 1～7.
     *
     * @param rawParameters runtime parameter values submitted by the caller, or {@code null}
     * @param genericErrors passed to {@code ReportQuery}; when {@code true}, database and stored-SQL errors are
     *                      rendered as for a VIEWER
     */
    public ReportResult render(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, JsonNode> rawParameters, QueryContext ctx, boolean genericErrors) {
        ParameterResolver.Resolved resolved = ParameterResolver.resolve(template, datasets, rawParameters, clock);
        QueryPlan plan = QueryPlan.of(template, parents, resolved.sourceFilters());
        List<Long> datasourceIds = new ArrayList<>(plan.sources().size());
        for (SourcePlan sourcePlan : plan.sources()) {
            DatasetLookup.Dataset ds = datasets.get(sourcePlan.source().datasetId());
            if (ds != null) {
                datasourceIds.add(ds.datasourceId());
            }
        }

        try (ReportSlots.Lease ignored = slots.acquire(datasourceIds)) {
            Instant generatedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            Map<String, ReportRows> rowsBySource = new LinkedHashMap<>(plan.sources().size() * 2);
            for (SourcePlan sourcePlan : plan.sources()) {
                ReportRows rows = runSource(sourcePlan, template, datasets, ctx, genericErrors);
                rowsBySource.put(sourcePlan.source().id(), rows);
            }
            return VerticalLayout.layout(template, parents, plan, rowsBySource, datasets, resolved.textValues(),
                    properties.maxCells(), generatedAt);
        }
    }

    private ReportRows runSource(SourcePlan sourcePlan, ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets, QueryContext ctx, boolean genericErrors) {
        Source source = sourcePlan.source();
        try {
            return queryService.runReport(sourcePlan.toQuery(ctx.entry(), genericErrors), ctx);
        } catch (ApiException e) {
            throw enrichQueryError(e, source, template, datasets);
        }
    }

    /**
     * Adds {@code sourceId} and a descriptive message (without actual field values) to {@code REPORT_DATA_INVALID} and
     * {@code REPORT_TOO_LARGE} coming from {@code query} (架构 §2.6.7, #534).
     */
    private static ApiException enrichQueryError(ApiException e, Source source, ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        if (e.code() == ErrorCode.REPORT_DATA_INVALID && e.details() instanceof ValueNotUniqueDetails details) {
            String cellId = details.cellId();
            String message = valueNotUniqueMessage(cellId, source, template, datasets);
            return ReportDataInvalidDetails.valueNotUnique(cellId, source.id(), message);
        }
        if (e.code() == ErrorCode.REPORT_TOO_LARGE && e.details() instanceof QueryRowsLimitDetails details) {
            String message = "来源“" + source.name() + "”的查询超过 " + details.max() + " 行上限，请缩小筛选范围";
            return ReportTooLargeDetails.exception(Limit.QUERY_ROWS, details.max(), source.id(), message);
        }
        return e;
    }

    private static String valueNotUniqueMessage(String cellId, Source source, ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        Cell cell = findCell(template, cellId);
        if (cell == null) {
            return "来源“" + source.name() + "”的取值格在同一组里有不止一个值，请改成分组或汇总";
        }
        String cellName = TemplateParser.cellName(cell.row(), cell.column());
        String fieldName = fieldLabel(cell, datasets.get(source.datasetId()));
        if (fieldName != null) {
            return cellName + " 取的“" + fieldName + "”在同一组里有不止一个值，请改成分组或汇总";
        }
        return cellName + " 取的字段在同一组里有不止一个值，请改成分组或汇总";
    }

    private static Cell findCell(ReportTemplate template, String cellId) {
        for (Cell cell : template.cells()) {
            if (cell.id().equals(cellId)) {
                return cell;
            }
        }
        return null;
    }

    private static String fieldLabel(Cell cell, DatasetLookup.Dataset dataset) {
        if (!(cell.content() instanceof Bound bound) || dataset == null) {
            return null;
        }
        Map<Long, DatasetLookup.Field> byId = new HashMap<>(dataset.fields().size() * 2);
        for (DatasetLookup.Field f : dataset.fields()) {
            byId.put(f.id(), f);
        }
        DatasetLookup.Field field = byId.get(bound.fieldId());
        if (field == null) {
            return null;
        }
        return field.displayName() != null && !field.displayName().isBlank()
                ? field.displayName()
                : field.columnName();
    }
}
