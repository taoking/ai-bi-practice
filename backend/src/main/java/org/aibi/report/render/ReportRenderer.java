package org.aibi.report.render;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import org.aibi.common.error.ApiException;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.export.CellTextTooLongException;
import org.aibi.export.ExcelExporter;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.ReportSqlQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.ReportProperties;
import org.aibi.report.formula.FormulaChecks.CheckedFormula;
import org.aibi.report.render.QueryPlan.DatasourcePlan;
import org.aibi.report.render.QueryPlan.ValueAlignment;
import org.aibi.report.render.ReportDataInvalidDetails.Reason;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Bound;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.ReportTooLargeDetails.Limit;
import org.aibi.report.template.TemplateParser;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * Renders a validated report template: resolves parameters, acquires {@link ReportSlots}, runs the
 * {@link QueryPlan} through {@link QueryService#runReport}, one datasource after the other, matches groups between
 * datasources, enriches {@code REPORT_DATA_INVALID} / {@code REPORT_TOO_LARGE} with source and cell details, and lays out
 * the result via {@link ReportLayout} (架构 §2.15.4～§2.15.6, §2.15.10). An export takes the same way and writes its file
 * before the slots are given back.
 */
@Component
public class ReportRenderer {

    private final QueryService queryService;
    private final ReportSlots slots;
    private final ReportProperties properties;
    private final Clock clock;
    private final ServerTimeZone serverTimeZone;
    private final ExcelExporter exporter;

    public ReportRenderer(QueryService queryService, ReportSlots slots, ReportProperties properties, Clock clock,
            ServerTimeZone serverTimeZone, ExcelExporter exporter) {
        this.queryService = queryService;
        this.slots = slots;
        this.properties = properties;
        this.clock = clock;
        this.serverTimeZone = serverTimeZone;
        this.exporter = exporter;
    }

    /**
     * An exported report.
     *
     * @param parameterNames of the parameters that had a value, also a default one; ascending
     */
    public record Export(int rowCount, int columnCount, List<String> parameterNames, byte[] xlsx) {
    }

    /**
     * Resolves parameters, executes queries and lays out a template that has already passed steps 1～7. Parameters are
     * checked before the slots are acquired (400 before 503); their texts, which can be large, are built after.
     *
     * @param rawParameters runtime parameter values submitted by the caller, or {@code null}
     * @param genericErrors passed to {@code ReportQuery}; when {@code true}, database and stored-SQL errors are
     *                      rendered as for a VIEWER, and the notices of the result name no source, field or value
     */
    public ReportResult render(ReportTemplate template, Parents parents, List<CheckedFormula> formulas,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, JsonNode> rawParameters, QueryContext ctx,
            boolean genericErrors) {
        return render(template, parents, formulas, datasets, rawParameters, ctx, genericErrors,
                (resolved, result) -> result);
    }

    /**
     * {@link #render(ReportTemplate, Parents, List, Map, Map, QueryContext, boolean) Renders} the report into an
     * {@code .xlsx} file, complete in memory. The slots are held until then (架构 §2.15.6).
     *
     * @throws ApiException also 422 {@code REPORT_TOO_LARGE} ({@code CELL_TEXT_LENGTH}) for a text Excel cannot hold
     */
    public Export export(String reportName, ReportTemplate template, Parents parents,
            List<CheckedFormula> formulas, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, JsonNode> rawParameters, QueryContext ctx, boolean genericErrors) {
        return render(template, parents, formulas, datasets, rawParameters, ctx, genericErrors, (resolved, result) -> {
            List<String> parameterNames = template.parameters().stream()
                    .filter(parameter -> Objects.nonNull(resolved.values().get(parameter.id())))
                    .map(ReportTemplate.Parameter::name).sorted().toList();
            return new Export(result.rowCount(), result.columnCount(), parameterNames, toXlsx(reportName, result));
        });
    }

    private byte[] toXlsx(String reportName, ReportResult result) {
        try {
            return exporter.exportXlsx(ReportExportAdapter.toSheet(reportName, result, serverTimeZone.zone()));
        } catch (CellTextTooLongException e) {
            throw ReportTooLargeDetails.cellTextLength(e.maxLength(), e.row(), e.column());
        }
    }

    /**
     * The SQL that {@link #render(ReportTemplate, Parents, List, Map, Map, QueryContext, boolean) rendering} the same now
     * would run, generated but not executed: needs no slot and no connection (架构 §2.6.8).
     *
     * @param ctx its {@code entry} is {@code REPORT_PREVIEW}, also for a saved report
     * @throws ApiException 400 for the parameters, those of {@link QueryService#generateReportSql}, and 422
     *                      {@code REPORT_TOO_LARGE} ({@code SQL_TEXT_LENGTH}), in this order
     */
    public ReportSql generateSql(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, JsonNode> rawParameters, QueryContext ctx) {
        QueryPlan plan = plan(template, parents, datasets, rawParameters).plan();
        ReportTimeBudget unused = queryService.reportTimeBudget();
        ReportSqlQuery request = new ReportSqlQuery(
                plan.datasources().stream().map(datasource -> datasource.toQuery(ctx.entry(), false, unused)).toList(),
                template.sources().stream().map(Source::datasetId).collect(Collectors.toCollection(TreeSet::new)));
        return ReportSql.of(template, queryService.generateReportSql(request, ctx, new SqlTextBudget()));
    }

    /** What is queried for these parameters now; the same for the result and for the SQL shown. */
    private record Planned(Instant now, ParameterResolver.Resolved resolved, QueryPlan plan) {
    }

    private Planned plan(ReportTemplate template, Parents parents, Map<Long, DatasetLookup.Dataset> datasets,
            Map<String, JsonNode> rawParameters) {
        // Read once: across midnight, "today" and the query time in the result must be of the same day (架构 §2.8.6).
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ParameterResolver.Resolved resolved = ParameterResolver.resolve(template, datasets, rawParameters,
                serverTimeZone.today(now));
        return new Planned(now, resolved, QueryPlan.of(template, parents, datasets, resolved.sourceFilters()));
    }

    /** @param finish what makes the answer of the result, still holding the slots */
    private <T> T render(ReportTemplate template, Parents parents, List<CheckedFormula> formulas,
            Map<Long, DatasetLookup.Dataset> datasets, Map<String, JsonNode> rawParameters, QueryContext ctx,
            boolean genericErrors, BiFunction<ParameterResolver.Resolved, ReportResult, T> finish) {
        Planned planned = plan(template, parents, datasets, rawParameters);
        ParameterResolver.Resolved resolved = planned.resolved();
        QueryPlan plan = planned.plan();
        List<Long> datasourceIds = plan.datasources().stream().map(DatasourcePlan::datasourceId).toList();

        try (ReportSlots.Lease ignored = slots.acquire(datasourceIds)) {
            Map<String, String> textValues = ParameterResolver.interpolateTexts(template, resolved);
            ReportResult result;
            try {
                result = ReportLayout.layout(template, parents, formulas, plan, read(plan, ctx, genericErrors),
                        datasets, textValues, properties.maxCells(), genericErrors, planned.now());
            } catch (ApiException e) {
                throw withSource(e, template, datasets);
            }
            return finish.apply(resolved, result);
        }
    }

    /** What the queries of all sources return, by source ID, with the numbers of the owner for each group. */
    private Map<String, ReportRows> read(QueryPlan plan, QueryContext ctx, boolean genericErrors) {
        if (plan.sources().isEmpty()) {
            return Map.of();
        }
        Map<String, ReportRows> rowsBySource = new HashMap<>(plan.sources().size() * 2);
        ReportTimeBudget budget = queryService.reportTimeBudget();
        for (DatasourcePlan datasource : plan.datasources()) {
            rowsBySource.putAll(queryService.runReport(datasource.toQuery(ctx.entry(), genericErrors, budget), ctx));
        }
        for (ValueAlignment alignment : plan.valueAlignments()) {
            String groupKey = alignment.groupKey();
            Object[] ownerValues = rowsBySource.get(alignment.ownerId()).groupValues().get(groupKey);
            rowsBySource.computeIfPresent(alignment.linkedId(),
                    (linkedId, rows) -> rows.alignedByValue(groupKey, ownerValues, linkedId));
        }
        return rowsBySource;
    }

    /**
     * Adds {@code sourceId} and a descriptive message (without actual field values) to {@code REPORT_DATA_INVALID} and
     * {@code REPORT_TOO_LARGE} with the details of {@code query} (架构 §2.6.7, §2.15.10).
     */
    private static ApiException withSource(ApiException e, ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        return switch (e.details()) {
            case ValueNotUniqueDetails details -> {
                Cell cell = cell(template, details.cellId());
                Bound bound = (Bound) cell.content();
                Source source = source(template, bound.sourceId());
                yield ReportDataInvalidDetails.exception(Reason.VALUE_NOT_UNIQUE, cell.id(), source.id(), nameOf(cell)
                        + " 取的“" + ReportNotices.fieldName(source, bound.fieldId(), datasets)
                        + "”在同一组里有不止一个值，请改成分组或汇总");
            }
            case ReportKeyDetails details -> keyProblem(details, template, datasets);
            case QueryRowsLimitDetails details -> {
                Source source = source(template, details.sourceKey());
                yield ReportTooLargeDetails.exception(Limit.QUERY_ROWS, details.max(), source.id(), "来源“" + source.name()
                        + "”的查询超过 " + details.max() + " 行上限，请缩小筛选范围");
            }
            case null, default -> e;
        };
    }

    private static ApiException keyProblem(ReportKeyDetails details, ReportTemplate template,
            Map<Long, DatasetLookup.Dataset> datasets) {
        Cell cell = cell(template, details.cellId());
        Group group = (Group) cell.content();
        Source source = source(template, details.sourceKey() == null ? group.sourceId() : details.sourceKey());
        boolean owner = source.id().equals(group.sourceId());
        String field = "来源“" + source.name() + "”的“" + ReportNotices.fieldName(source,
                owner ? group.fieldId() : source.linkTo(cell.id()).fieldId(), datasets) + "”";
        Reason reason = Reason.valueOf(details.reason());
        String message = reason == Reason.KEY_COLLATION_MISMATCH
                ? field + "和 " + nameOf(cell) + " 的字段排序规则不同，不能关联，请联系管理员统一"
                : field + "有几个分组显示为同一个值，不能用来关联，请换一个字段";
        return ReportDataInvalidDetails.exception(reason, cell.id(), source.id(), message);
    }

    private static String nameOf(Cell cell) {
        return TemplateParser.cellName(cell.row(), cell.column());
    }

    private static Cell cell(ReportTemplate template, String cellId) {
        return template.cells().stream().filter(cell -> cell.id().equals(cellId)).findFirst().orElseThrow();
    }

    private static Source source(ReportTemplate template, String sourceId) {
        return template.sources().stream().filter(source -> source.id().equals(sourceId)).findFirst().orElseThrow();
    }
}
