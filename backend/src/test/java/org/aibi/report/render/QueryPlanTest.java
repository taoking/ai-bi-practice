package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.aibi.query.request.ReportQuery;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spi.DatasetLookup;
import org.aibi.report.template.Parents;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.TemplateNormalizer;
import org.aibi.report.template.TemplateParser;
import org.aibi.report.template.TemplateValidator;
import org.aibi.report.template.Templates;
import org.aibi.report.template.Templates.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Unit tests for {@link QueryPlan} against {@code report-samples/valid} and edge cases (架构 §2.15.4). */
class QueryPlanTest {

    private static final int SUPPORTED_SPRINT = 1;
    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    static List<Sample> validSamples() {
        return Templates.samples("valid").stream()
                .filter(s -> s.availableFrom() <= SUPPORTED_SPRINT
                        || s.name().equals("valid/parameter-date-offset.json"))
                .toList();
    }

    @ParameterizedTest
    @MethodSource("validSamples")
    void queryPlanMatchesExpectedQueryCountForEveryValidSample(Sample sample) {
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(sample.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        QueryPlan plan = QueryPlan.of(template, parents, Map.of());

        assertThat(plan.totalQueries()).isEqualTo(sample.expect().get("queryCount").asInt());
    }

    @Test
    void t1DetailColumnsFollowTemplateColumnOrderAndGroupReusesAggregates() {
        Sample t1 = Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith("t1-group-detail-subtotal.json")).findFirst().orElseThrow();
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(t1.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        QueryPlan plan = QueryPlan.of(template, parents);

        assertThat(plan.sources()).hasSize(1);
        QueryPlan.SourcePlan sp = plan.sources().getFirst();
        assertThat(sp.levels()).hasSize(3);

        // Detail level for c-b3 must list columns in template column order: B3, C3, D3, E3.
        ReportQuery.Detail detail = sp.levels().stream()
                .filter(ReportQuery.Detail.class::isInstance)
                .map(ReportQuery.Detail.class::cast)
                .findFirst().orElseThrow();
        assertThat(detail.groupKeys()).containsExactly("c-a3");
        assertThat(detail.columns()).extracting(ReportQuery.Column::key)
                .containsExactly("c-b3", "c-c3", "c-d3", "c-e3");

        // c-a3 prefers Aggregates([c-a3]) over Detail([c-a3]).
        QueryPlan.GroupBinding a3 = sp.groupBindings().get("c-a3");
        assertThat(sp.levels().get(a3.levelIndex())).isInstanceOf(ReportQuery.Aggregates.class);
        assertThat(a3.parentPositions()).isEmpty();
        assertThat(a3.selfPosition()).isZero();
    }

    @Test
    void unusedSourceProducesNoQuery() {
        ReportTemplate template = new ReportTemplate(1, 1, 1,
                List.of(new ReportTemplate.Source("s1", "订单", 1L, List.of())),
                List.of(new ReportTemplate.Cell("c1", 1, 1, null, ReportTemplate.Parent.AUTO,
                        new ReportTemplate.Text("hello"))));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        QueryPlan plan = QueryPlan.of(template, parents);

        assertThat(plan.sources()).isEmpty();
        assertThat(plan.totalQueries()).isZero();
    }

    /** Skipping the filter instead would query everything. */
    @Test
    void refusesUnresolvedParameterFilters() {
        ReportTemplate template = new ReportTemplate(1, 1, 1,
                List.of(new ReportTemplate.Parameter("p1", "区域", ReportTemplate.ParameterType.SINGLE_SELECT,
                        ReportTemplate.ParameterValueType.STRING, false, null, null)),
                List.of(new ReportTemplate.Source("s1", "订单", 1L, List.of(
                        new ReportTemplate.Filter(104, FilterOperator.EQ, List.of("华东"), null, null),
                        new ReportTemplate.Filter(104, FilterOperator.EQ, List.of(), "p1", null)))),
                List.of(new ReportTemplate.Cell("c1", 1, 1, null, ReportTemplate.Parent.AUTO,
                        new ReportTemplate.Aggregate("s1", 110L, Aggregation.SUM))));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        assertThatThrownBy(() -> QueryPlan.of(template, parents)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sources[0].filters[1]");
    }
}
