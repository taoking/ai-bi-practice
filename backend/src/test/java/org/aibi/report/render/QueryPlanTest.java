package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.aibi.query.request.ReportQuery;
import org.aibi.query.spec.SortDirection;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.request.ReportSourcesQuery;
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

    private static final Map<Long, DatasetLookup.Dataset> DATASETS = Templates.fixtureDatasets();

    static List<Sample> validSamples() {
        return Templates.implementedSamples("valid");
    }

    @ParameterizedTest
    @MethodSource("validSamples")
    void queryPlanMatchesExpectedQueryCountForEveryValidSample(Sample sample) {
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(sample.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        QueryPlan plan = QueryPlan.of(template, parents, DATASETS, Map.of());

        assertThat(plan.totalQueries()).isEqualTo(sample.expect().get("queryCount").asInt());
    }

    @Test
    void t1DetailColumnsFollowTemplateColumnOrderAndGroupReusesAggregates() {
        Sample t1 = Templates.samples("valid").stream()
                .filter(s -> s.name().endsWith("t1-group-detail-subtotal.json")).findFirst().orElseThrow();
        ReportTemplate template = TemplateNormalizer.normalize(TemplateParser.parse(t1.template()));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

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

        QueryPlan plan = QueryPlan.of(template, parents, DATASETS);

        assertThat(plan.sources()).isEmpty();
        assertThat(plan.totalQueries()).isZero();
    }

    /** Skipping the filter instead would query everything. */
    @Test
    void refusesUnresolvedParameterFilters() {
        ReportTemplate template = new ReportTemplate(1, 1, 1,
                List.of(new ReportTemplate.Parameter("p1", "区域", ReportTemplate.ParameterType.SINGLE_SELECT,
                        ReportTemplate.ParameterValueType.STRING, false, null, null)), List.of(),
                List.of(new ReportTemplate.Source("s1", "订单", 1L, List.of(
                        new ReportTemplate.Filter(104, FilterOperator.EQ, List.of("华东"), null, null),
                        new ReportTemplate.Filter(104, FilterOperator.EQ, List.of(), "p1", null)))),
                List.of(new ReportTemplate.Cell("c1", 1, 1, null, ReportTemplate.Parent.AUTO,
                        new ReportTemplate.Aggregate("s1", 110L, Aggregation.SUM))));
        Parents parents = TemplateValidator.validate(template, DATASETS);

        assertThatThrownBy(() -> QueryPlan.of(template, parents, DATASETS)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sources[0].filters[1]");
    }

    // ---- several sources --------------------------------------------------------------------------

    private static QueryPlan planOf(String sample) {
        ReportTemplate template = Templates.normalized(Templates.sample("valid", sample).template());
        return QueryPlan.of(template, TemplateValidator.validate(template, DATASETS), DATASETS, Map.of());
    }

    @Test
    void sourcesOfOneDatasourceAreMatchedByItsDatabase() {
        QueryPlan plan = planOf("t3-multi-source.json");

        assertThat(plan.datasources()).singleElement().satisfies(datasource -> {
            assertThat(datasource.datasourceId()).isEqualTo(1);
            assertThat(datasource.sources()).extracting(source -> source.source().id())
                    .containsExactly("r", "cur", "prev");
            assertThat(datasource.alignments()).containsExactly(
                    new ReportSourcesQuery.Alignment("c-a3", "r", List.of("cur", "prev")));
        });
        assertThat(plan.valueAlignments()).isEmpty();
        // The group of another source, by the linked field and as its owner sorts it.
        assertThat(plan.source("cur").groups())
                .containsExactly(new ReportQuery.Group("c-a3", 104, null, SortDirection.ASC));
        assertThat(plan.source("cur").linkedGroups()).containsExactly("c-a3");
        assertThat(plan.source("cur").groupBindings()).isEmpty();
        assertThat(plan.source("r").linkedGroups()).isEmpty();
    }

    @Test
    void sourcesOfOtherDatasourcesAreMatchedByValue() {
        QueryPlan plan = planOf("links-cross-datasource.json");

        assertThat(plan.datasources()).extracting(QueryPlan.DatasourcePlan::datasourceId).containsExactly(1L, 2L);
        assertThat(plan.datasources()).allMatch(datasource -> datasource.alignments().isEmpty());
        assertThat(plan.valueAlignments()).containsExactly(new QueryPlan.ValueAlignment("c-a2", "r", "cur", true));
    }

    /** By day in a datasource: no text, so nothing to ask the database, but the numbers have to be those of the owner. */
    @Test
    void groupsThatAreNoTextsAreMatchedWithoutAQuery() {
        ReportTemplate template = Templates.normalized(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':2,'sources':[{'id':'a','name':'a','datasetId':1},
                 {'id':'b','name':'b','datasetId':1,'links':[{'fieldId':102,'cellId':'g'}]}],'cells':[
                 {'id':'g','row':1,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'a','fieldId':102,
                  'timeGrain':'MONTH','direction':'DESC'}},
                 {'id':'n','row':1,'column':2,'content':{'type':'AGGREGATE','sourceId':'b','fieldId':110,
                  'aggregation':'SUM'}}]}"""));

        QueryPlan plan = QueryPlan.of(template, TemplateValidator.validate(template, DATASETS), DATASETS);

        assertThat(plan.totalQueries()).isEqualTo(2);
        assertThat(plan.datasources().getFirst().alignments())
                .containsExactly(new ReportSourcesQuery.Alignment("g", "a", List.of("b")));
        assertThat(plan.source("b").groups())
                .containsExactly(new ReportQuery.Group("g", 102, TimeGrain.MONTH, SortDirection.DESC));
    }

    /** Only a value by a group of another source can be one that the report does not show. */
    @Test
    void severalValuesAreLeftToTheReportOnlyByALinkedGroup() {
        ReportTemplate template = Templates.normalized(Templates.json("""
                {'templateVersion':1,'rowCount':1,'columnCount':3,'sources':[{'id':'a','name':'a','datasetId':2},
                 {'id':'b','name':'b','datasetId':1,'links':[{'fieldId':104,'cellId':'g'}]}],'cells':[
                 {'id':'g','row':1,'column':1,'expand':'DOWN','content':{'type':'GROUP','sourceId':'a','fieldId':202,
                  'direction':'ASC'}},
                 {'id':'own','row':1,'column':2,'content':{'type':'VALUE','sourceId':'a','fieldId':203}},
                 {'id':'linked','row':1,'column':3,'content':{'type':'VALUE','sourceId':'b','fieldId':105}}]}"""));

        QueryPlan plan = QueryPlan.of(template, TemplateValidator.validate(template, DATASETS), DATASETS);

        assertThat(plan.source("a").levels()).contains(new ReportQuery.UniqueValue(List.of("g"), "own", 203, false));
        assertThat(plan.source("b").levels())
                .containsExactly(new ReportQuery.UniqueValue(List.of("g"), "linked", 105, true));
    }
}
