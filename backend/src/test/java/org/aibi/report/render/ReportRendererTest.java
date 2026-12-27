package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.export.ExcelExporter;
import org.aibi.export.TabularSheet;
import org.aibi.query.QueryService;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.Aggregation;
import org.aibi.report.ReportProperties;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportInvalidDetails;
import org.aibi.report.template.ReportInvalidReason;
import org.aibi.report.template.ReportProblem;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Aggregate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Formula;
import org.aibi.report.template.ReportTemplate.Parameter;
import org.aibi.report.template.ReportTemplate.ParameterPart;
import org.aibi.report.template.ReportTemplate.ParameterType;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.RelativeDefault;
import org.aibi.report.template.ReportTemplate.RelativePreset;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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

    @Test
    void theDefaultDateAndTheQueryTimeComeFromOneReadingOfTheClock() {
        ReportResult result = renderer.render(TODAY, PARENTS, Map.of(), null, CONTEXT, false);

        assertThat(result.cells().getFirst().value()).isEqualTo("2026-06-30 ~ 2026-06-30");
        assertThat(result.generatedAt()).isEqualTo(Instant.parse("2026-07-01T03:59:59.999999Z"));
        assertThat(clock.readings).hasValue(1);
    }

    @Test
    void theFooterOfAnExportHasTheSameDayAsTheDefaultDate() {
        when(exporter.exportXlsx(any())).thenReturn(new byte[0]);

        renderer.export("日报", TODAY, PARENTS, Map.of(), null, CONTEXT, false);

        ArgumentCaptor<TabularSheet> sheet = ArgumentCaptor.forClass(TabularSheet.class);
        verify(exporter).exportXlsx(sheet.capture());
        assertThat(sheet.getValue().cells().getFirst().value()).isEqualTo("2026-06-30 ~ 2026-06-30");
        assertThat(sheet.getValue().footerLines())
                .containsExactly("取数时间：2026-06-30 23:59:59（America/New_York，UTC-04:00）");
        assertThat(clock.readings).hasValue(1);
    }

    /** Until #591: nothing is queried, and no empty cell is shown for the formula. */
    @Test
    void aReportWithAFormulaIsRefusedBeforeAnyQuery() {
        ReportTemplate template = new ReportTemplate(1, 1, 1, List.of(new Source("s", "a", 1, List.of())),
                List.of(new Cell("c1", 1, 1, null, Parent.AUTO, new Aggregate("s", 1, Aggregation.SUM)),
                        new Cell("c2", 1, 1, null, Parent.AUTO, new Formula("1 + 1"))));

        ApiException refused = catchThrowableOfType(ApiException.class, () -> renderer.render(template,
                Parents.resolve(template), Map.of(), null, CONTEXT, false));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_INVALID);
        assertThat(refused).hasMessage("公式还不能计算");
        assertThat(((ReportInvalidDetails) refused.details()).problems()).singleElement()
                .extracting(ReportProblem::reason).isEqualTo(ReportInvalidReason.INVALID_STRUCTURE);
        verifyNoInteractions(queryService);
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
