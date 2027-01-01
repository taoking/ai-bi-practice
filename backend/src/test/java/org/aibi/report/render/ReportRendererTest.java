package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.error.ValidationFailedException;
import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.common.type.DataType;
import org.aibi.export.ExcelExporter;
import org.aibi.export.TabularSheet;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.request.ReportSourcesQuery;
import org.aibi.query.request.ReportSqlQuery;
import org.aibi.query.request.ReportTimeBudget;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.QueryRowsLimitDetails;
import org.aibi.query.result.ReportKeyDetails;
import org.aibi.query.result.ReportRows;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.query.spi.FieldRole;
import org.aibi.report.ReportProperties;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Expand;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Group;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterPart;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.SourceLink;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTemplate.Value;
import org.aibi.report.template.ReportTooLargeDetails;
import org.aibi.report.template.SentPositions;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import tools.jackson.databind.JsonNode;

/** The one point in time of a report (架构 §2.8.6). */
class ReportRendererTest {

    /** One cell with the text of a parameter whose default is today. */
    private static final ReportTemplate TODAY = new ReportTemplate(1, 1, 1,
            List.of(new Parameter("p1", "日期", ParameterType.DATE_RANGE, null, true, null,
                    new RelativeDefault(RelativePreset.TODAY))),
            List.of(), List.of(), List.of(new Cell("c1", 1, 1, null, Parent.AUTO,
                    new Text("", List.of(new ParameterPart("p1"))))));
    private static final Parents PARENTS = Parents.resolve(TODAY);
    private static final QueryContext CONTEXT = QueryContext.ofReport(1, Role.ADMIN, QueryEntry.REPORT_PREVIEW, null);

    /**
     * The last microsecond of June 30 in New York, already July 1 in UTC, so that a "today" in UTC fails here; a second
     * later at every further reading.
     */
    private final TickingClock clock = new TickingClock(Instant.parse("2026-07-01T03:59:59.999999Z"));
    private final ExcelExporter exporter = mock(ExcelExporter.class);
    private final QueryService queryService = mock(QueryService.class);
    private final ReportRenderer renderer = new ReportRenderer(queryService, new ReportSlots(1, 1, 5),
            new ReportProperties(100_000, 1, 1), clock, new ServerTimeZone(ZoneId.of("America/New_York")), exporter);

    @BeforeEach
    void setUp() {
        when(queryService.reportTimeBudget()).thenReturn(new ReportTimeBudget(Duration.ofSeconds(30)));
    }

    @Test
    void theDefaultDateAndTheQueryTimeComeFromOneReadingOfTheClock() {
        ReportResult result = renderer.render(TODAY, PARENTS, List.of(), Map.of(), null, CONTEXT, false);

        assertThat(result.cells().getFirst().value()).isEqualTo("2026-06-30 ~ 2026-06-30");
        assertThat(result.generatedAt()).isEqualTo(Instant.parse("2026-07-01T03:59:59.999999Z"));
        assertThat(clock.readings).hasValue(1);
    }

    @Test
    void theFooterOfAnExportHasTheSameDayAsTheDefaultDate() {
        when(exporter.exportXlsx(any())).thenReturn(new byte[0]);

        renderer.export("日报", TODAY, PARENTS, List.of(), Map.of(), null, CONTEXT, false);

        ArgumentCaptor<TabularSheet> sheet = ArgumentCaptor.forClass(TabularSheet.class);
        verify(exporter).exportXlsx(sheet.capture());
        assertThat(sheet.getValue().cells().getFirst().value()).isEqualTo("2026-06-30 ~ 2026-06-30");
        assertThat(sheet.getValue().footerLines())
                .containsExactly("取数时间：2026-06-30 23:59:59（America/New_York，UTC-04:00）");
        assertThat(clock.readings).hasValue(1);
    }

    /** Of constants alone, so that there is no source and no query. */
    @Test
    void formulasAreCalculated() {
        ReportTemplate template = TemplateNormalizer.normalize(new ReportTemplate(1, 1, 1, List.of(),
                List.of(new Cell("c1", 1, 1, null, Parent.AUTO, new Formula("1 / 3")))));
        TemplateValidator.Checked checked = TemplateValidator.validate(template, Map.of(), SentPositions.of(template));

        ReportResult result = renderer.render(template, checked.parents(), checked.formulas(), Map.of(), null, CONTEXT,
                false);

        assertThat(result.cells()).singleElement().extracting(ReportResult.Cell::value)
                .isEqualTo(new BigDecimal("0.33333333"));
        verify(queryService, never()).runReport(any(ReportSourcesQuery.class), any());
    }

    // ---- problems in the data of a source ----------------------------------------------------------

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Map.of(1L, dataset(1, 7), 2L, dataset(2, 7), 3L,
            dataset(3, 8));

    private static DatasetLookup.Dataset dataset(long id, long datasource) {
        return new DatasetLookup.Dataset(id, datasource, DatasetKind.TABLE, "sample", "t", null, List.of(
                new DatasetLookup.Field(10 * id + 1, "city", 1, DataType.STRING, false, "城市" + id, FieldRole.DIMENSION,
                        null, false),
                new DatasetLookup.Field(10 * id + 2, "region", 2, DataType.STRING, false, "区域" + id,
                        FieldRole.DIMENSION, null, false)));
    }

    /** City of s1 in A1, and of the others, in the same and in another datasource, how many cities and which one. */
    private static final ReportTemplate SOURCES = new ReportTemplate(1, 1, 4, List.of(
            new Source("s1", "区域", 1, List.of()),
            new Source("s2", "本月", 2, List.of(), List.of(new SourceLink(21, "a1"))),
            new Source("s3", "外部", 3, List.of(), List.of(new SourceLink(31, "a1")))),
            List.of(new Cell("a1", 1, 1, Expand.DOWN, Parent.AUTO, new Group("s1", 11, null, SortDirection.ASC)),
                    new Cell("b1", 1, 2, null, Parent.AUTO, new Aggregate("s2", 21, Aggregation.COUNT)),
                    new Cell("c1", 1, 3, null, Parent.AUTO, new Aggregate("s3", 31, Aggregation.COUNT)),
                    new Cell("d1", 1, 4, null, Parent.AUTO, new Value("s3", 31))));

    private static ReportRows rows(int levels, Object... cities) {
        List<ReportRows.Row> rows = IntStream.rangeClosed(1, cities.length)
                .mapToObj(i -> new ReportRows.Row(new int[] {i}, new Object[] {1L})).toList();
        return new ReportRows(Collections.nCopies(levels, new ReportRows.LevelRows(List.of("a1"), rows)),
                Map.of("a1", cities));
    }

    private ApiException refused() {
        return refused(renderer, SOURCES);
    }

    private static ApiException refused(ReportRenderer renderer, ReportTemplate template) {
        return catchThrowableOfType(ApiException.class, () -> renderer.render(template, Parents.resolve(template),
                List.of(), DATASETS, null, CONTEXT, false));
    }

    /** Not only of the first: the other would get more queries at a time than allowed. */
    @Test
    void aReportNeedsASlotOfEachOfItsDatasources() {
        ReportSlots slots = new ReportSlots(2, 1, 5);
        ReportRenderer limited = new ReportRenderer(queryService, slots, new ReportProperties(100_000, 2, 1), clock,
                new ServerTimeZone(ZoneOffset.UTC), exporter);

        for (long full : new long[] {7, 8}) {
            try (ReportSlots.Lease ignored = slots.acquire(List.of(full))) {
                assertThat(refused(limited, SOURCES).code()).isEqualTo(ErrorCode.QUERY_BUSY);
                // The global slot and that of the other datasource are free again.
                slots.acquire(List.of(15 - full)).close();
            }
        }
        verify(queryService, never()).runReport(any(ReportSourcesQuery.class), any());
    }

    @Test
    void oneRequestForEachDatasourceWithinOneBudgetAndTheRestMatchedByValue() {
        ReportTimeBudget budget = new ReportTimeBudget(Duration.ofSeconds(30));
        when(queryService.reportTimeBudget()).thenReturn(budget);
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenReturn(Map.of("s1", rows(1, "A", "B"), "s2", rows(1, "A", "B")))
                .thenReturn(Map.of("s3", rows(2, "B")));

        ReportResult result = renderer.render(SOURCES, Parents.resolve(SOURCES), List.of(), DATASETS, null, CONTEXT, true);

        assertThat(result.cells()).extracting(ReportResult.Cell::value).containsExactly("A", 1L, 0L, null, "B", 1L, 1L, 1L);
        ArgumentCaptor<ReportSourcesQuery> queries = ArgumentCaptor.forClass(ReportSourcesQuery.class);
        verify(queryService, times(2)).runReport(queries.capture(), any());
        verify(queryService, times(1)).reportTimeBudget();
        ReportSourcesQuery first = queries.getAllValues().getFirst();
        ReportSourcesQuery second = queries.getAllValues().getLast();
        assertThat(first.sources()).extracting(ReportSourcesQuery.SourceQuery::key).containsExactly("s1", "s2");
        assertThat(first.alignments()).containsExactly(new ReportSourcesQuery.Alignment("a1", "s1", List.of("s2")));
        assertThat(second.sources()).extracting(ReportSourcesQuery.SourceQuery::key).containsExactly("s3");
        assertThat(second.alignments()).isEmpty();
        assertThat(queries.getAllValues()).allSatisfy(query -> {
            assertThat(query.budget()).isSameAs(budget);
            assertThat(query.sources()).allMatch(source -> source.query().genericErrors());
        });
    }

    /** The field is the one linked to the group in question, here the second. */
    @Test
    void theSourceOfAProblemWithTheGroupsIsNamed() {
        ReportTemplate template = new ReportTemplate(1, 1, 3, List.of(new Source("s1", "区域", 1, List.of()),
                new Source("s2", "本月", 2, List.of(), List.of(new SourceLink(22, "a0"), new SourceLink(21, "a1")))),
                List.of(new Cell("a0", 1, 1, Expand.DOWN, Parent.AUTO, new Group("s1", 12, null, SortDirection.ASC)),
                        new Cell("a1", 1, 2, Expand.DOWN, Parent.AUTO, new Group("s1", 11, null, SortDirection.ASC)),
                        new Cell("b1", 1, 3, null, Parent.AUTO, new Aggregate("s2", 21, Aggregation.COUNT))));
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenThrow(new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                        new ReportKeyDetails(ReportKeyDetails.KEY_COLLATION_MISMATCH, "a1", "s2")))
                .thenThrow(new ApiException(ErrorCode.REPORT_DATA_INVALID, null,
                        new ReportKeyDetails(ReportKeyDetails.KEY_AMBIGUOUS, "a1", null)));

        ApiException collation = refused(renderer, template);
        assertThat(collation.code()).isEqualTo(ErrorCode.REPORT_DATA_INVALID);
        assertThat(collation).hasMessage("来源“本月”的“城市2”和 B1 的字段排序规则不同，不能关联，请联系管理员统一");
        assertThat(collation.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.KEY_COLLATION_MISMATCH, "a1", "s2"));

        // Without a source it is the owner of the group.
        ApiException ambiguous = refused(renderer, template);
        assertThat(ambiguous).hasMessage("来源“区域”的“城市1”有几个分组显示为同一个值，不能用来关联，请换一个字段");
        assertThat(ambiguous.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.KEY_AMBIGUOUS, "a1", "s1"));
    }

    /** Also when it only shows in matching by value, after all queries. */
    @Test
    void groupsOfAnotherDatasourceWithTheSameValue() {
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenReturn(Map.of("s1", rows(1, "A"), "s2", rows(1, "A")))
                .thenReturn(Map.of("s3", rows(2, "B", "B")));

        assertThat(refused().details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.KEY_AMBIGUOUS, "a1", "s3"));
    }

    @Test
    void theSourceWithTooManyRowsIsNamed() {
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenThrow(new ApiException(
                ErrorCode.REPORT_TOO_LARGE, null, new QueryRowsLimitDetails(QueryRowsLimitDetails.LIMIT, 10_000, "s2")));

        ApiException refused = refused();

        assertThat(refused).hasMessageContaining("本月").hasMessageContaining("10000");
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(ReportTooLargeDetails.Limit.QUERY_ROWS, 10_000,
                "s2"));
    }

    /** B has several values: nothing to complain about as long as the report has no row for it. */
    @Test
    void severalValuesMatterOnlyWhereTheyAreShown() {
        ReportRows linked = new ReportRows(List.of(
                new ReportRows.LevelRows(List.of("a1"), List.of(new ReportRows.Row(new int[] {1}, new Object[] {1L}),
                        new ReportRows.Row(new int[] {2}, new Object[] {2L}))),
                new ReportRows.LevelRows(List.of("a1"), List.of(new ReportRows.Row(new int[] {1}, new Object[] {"x"}),
                        new ReportRows.Row(new int[] {2}, new Object[0], true)))), Map.of("a1", new Object[] {"A", "B"}));
        when(queryService.runReport(any(ReportSourcesQuery.class), any()))
                .thenReturn(Map.of("s1", rows(1, "A"), "s2", rows(1, "A"))).thenReturn(Map.of("s3", linked))
                .thenReturn(Map.of("s1", rows(1, "A", "B"), "s2", rows(1, "A"))).thenReturn(Map.of("s3", linked));

        ReportResult result = renderer.render(SOURCES, Parents.resolve(SOURCES), List.of(), DATASETS, null, CONTEXT, false);
        assertThat(result.cells()).extracting(ReportResult.Cell::value).containsExactly("A", 1L, 1L, "x");
        assertThat(result.notices()).singleElement().extracting(ReportResult.Notice::code).isEqualTo("UNMATCHED_GROUPS");

        ApiException refused = refused();
        assertThat(refused).hasMessage("D1 取的“城市3”在同一组里有不止一个值，请改成分组或汇总");
        assertThat(refused.details()).isEqualTo(new ReportDataInvalidDetails(
                ReportDataInvalidDetails.Reason.VALUE_NOT_UNIQUE, "d1", "s3"));
    }

    // ---- the SQL -----------------------------------------------------------------------------------

    static List<Templates.Sample> samples() {
        return Templates.implementedSamples("valid");
    }

    private ReportRenderer rendererAt(TickingClock sameMoment, ReportSlots slots) {
        return new ReportRenderer(queryService, slots, new ReportProperties(100_000, 1, 1), sameMoment,
                new ServerTimeZone(ZoneId.of("America/New_York")), exporter);
    }

    /** Defaults, relative dates and offsets included: both start at the last microsecond of a month. */
    @ParameterizedTest
    @MethodSource("samples")
    void theSqlIsOfExactlyWhatIsQueriedAtTheSameMoment(Templates.Sample sample) {
        Map<Long, DatasetLookup.Dataset> datasets = Templates.fixtureDatasets();
        ReportTemplate template = TemplateValidator.resolveParameterValueTypes(Templates.normalized(sample.template()),
                datasets);
        Parents parents = Parents.resolve(template);
        List<ReportSourcesQuery> run = new ArrayList<>();
        when(queryService.runReport(any(ReportSourcesQuery.class), any())).thenAnswer(call -> {
            run.add(call.getArgument(0));
            return Map.of();
        });
        // There are no rows to lay out: only what was asked for matters.
        catchThrowable(() -> renderer.render(template, parents, List.of(), datasets, null, CONTEXT, false));
        ArgumentCaptor<ReportSqlQuery> shown = ArgumentCaptor.forClass(ReportSqlQuery.class);
        when(queryService.generateReportSql(shown.capture(), any(), any())).thenReturn(noStatements(template));

        TickingClock sameMoment = new TickingClock(clock.start);
        ReportSlots slots = new ReportSlots(1, 1, 5);
        try (ReportSlots.Lease ignored = slots.acquire(List.of(1L))) {
            rendererAt(sameMoment, slots).generateSql(template, parents, datasets, null, CONTEXT);
        }

        assertThat(shown.getValue().datasources()).map(ReportSourcesQuery::sources)
                .isEqualTo(run.stream().map(ReportSourcesQuery::sources).toList());
        assertThat(shown.getValue().datasources()).map(ReportSourcesQuery::alignments)
                .isEqualTo(run.stream().map(ReportSourcesQuery::alignments).toList());
        // Those that no cell uses too, but not those that only offer values.
        assertThat(shown.getValue().datasetIds())
                .containsExactlyInAnyOrderElementsOf(template.sources().stream().map(Source::datasetId).distinct().toList());
        assertThat(sameMoment.readings).hasValue(1);
    }

    private static GeneratedReportSql noStatements(ReportTemplate template) {
        return new GeneratedReportSql(10_000, template.sources().stream().map(Source::datasetId).distinct()
                .collect(Collectors.toMap(id -> id, id -> new GeneratedReportSql.Datasource(1, "POSTGRESQL", "UTC"))),
                Map.of(), List.of());
    }

    @Test
    void theParametersAreCheckedLikeThoseOfTheResult() {
        ReportTemplate template = new ReportTemplate(1, 1, 1,
                List.of(new Parameter("p1", "日期", ParameterType.DATE_RANGE, null, true, null, null)), List.of(),
                List.of(), List.of());
        Parents parents = Parents.resolve(template);
        for (Map<String, JsonNode> parameters : Arrays.<Map<String, JsonNode>>asList(null, Map.of(),
                Map.of("p1", Templates.json("{'x':1}")), Map.of("p2", Templates.json("{}")))) {
            var result = catchThrowableOfType(ValidationFailedException.class, () -> renderer.render(template, parents,
                    List.of(), Map.of(), parameters, CONTEXT, false));
            var sql = catchThrowableOfType(ValidationFailedException.class, () -> renderer.generateSql(template, parents,
                    Map.of(), parameters, CONTEXT));
            assertThat(sql.fieldErrors()).isNotEmpty().isEqualTo(result.fieldErrors());
        }
        verify(queryService, never()).generateReportSql(any(), any(), any());
    }

    /** Nothing more is generated once the text is too long. */
    @Test
    void theTextIsCountedWhileItIsGenerated() {
        AtomicInteger generated = new AtomicInteger();
        when(queryService.generateReportSql(any(), any(), any())).thenAnswer(call -> {
            LongConsumer length = call.getArgument(2);
            for (int i = 0; i < 30; i++) {
                generated.incrementAndGet();
                length.accept(400_000);
            }
            return noStatements(TODAY);
        });

        ApiException refused = catchThrowableOfType(ApiException.class,
                () -> renderer.generateSql(TODAY, PARENTS, Map.of(), null, CONTEXT));

        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(ReportTooLargeDetails.Limit.SQL_TEXT_LENGTH,
                1_000_000, null));
        assertThat(generated).hasValue(3);
    }

    private static final class TickingClock extends Clock {

        private final Instant start;
        private final AtomicInteger readings = new AtomicInteger();

        TickingClock(Instant start) {
            this.start = start;
        }

        @Override
        public Instant instant() {
            return start.plusSeconds(readings.getAndIncrement());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }
    }
}
