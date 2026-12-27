package org.aibi.report.template;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.aibi.query.result.Aggregation;
import org.aibi.query.spec.FilterOperator;
import org.aibi.query.spec.SortDirection;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.TemplateUsage.FieldRef;
import org.junit.jupiter.api.Test;

/** What a template uses (架构 §2.15.3): built by hand, so that several sources can be tested before Sprint 3. */
class TemplateUsageTest {

    private static final ReportTemplate TEMPLATE = new ReportTemplate(1, 1, 5, List.of(
            new ReportTemplate.Source("s1", "a", 9, List.of(
                    new ReportTemplate.Filter(91, FilterOperator.IS_NULL, List.of()),
                    new ReportTemplate.Filter(92, FilterOperator.IS_NULL, List.of()))),
            new ReportTemplate.Source("s2", "b", 3, List.of(), List.of(new ReportTemplate.SourceLink(33, "c2"))),
            new ReportTemplate.Source("s3", "again the first dataset", 9, List.of()),
            new ReportTemplate.Source("s4", "no cell uses it", 5, List.of())),
            List.of(cell(1, new ReportTemplate.Text("x")),
                    cell(2, new ReportTemplate.Group("s1", 92, null, SortDirection.ASC)),
                    cell(3, new ReportTemplate.Detail("s2", 31, List.of(
                            new ReportTemplate.Sort(32, SortDirection.ASC),
                            new ReportTemplate.Sort(31, SortDirection.DESC)))),
                    cell(4, new ReportTemplate.Value("s3", 93)),
                    cell(5, new ReportTemplate.Aggregate("s3", 91, Aggregation.SUM))));

    private static ReportTemplate.Cell cell(int column, ReportTemplate.Content content) {
        return new ReportTemplate.Cell("c" + column, 1, column, null, Parent.AUTO, content);
    }

    @Test
    void datasetsOfEverySourceOnceAscending() {
        assertThat(TemplateUsage.datasetIds(TEMPLATE)).containsExactly(3L, 5L, 9L);
    }

    @Test
    void fieldsOfCellsSortKeysFiltersAndLinksOnceEach() {
        assertThat(TemplateUsage.fields(TEMPLATE)).containsExactlyInAnyOrder(new FieldRef(9, 91), new FieldRef(9, 92),
                new FieldRef(9, 93), new FieldRef(3, 31), new FieldRef(3, 32),
                new FieldRef(3, 33));
    }

    @Test
    void nothingIsUsedByAnEmptyTemplate() {
        ReportTemplate empty = new ReportTemplate(1, 1, 1, List.of(), List.of());

        assertThat(TemplateUsage.datasetIds(empty)).isEmpty();
        assertThat(TemplateUsage.fields(empty)).isEmpty();
    }

    @Test
    void includesParameterOptionSourceDatasetsAndFields() {
        ReportTemplate withParams = new ReportTemplate(1, 1, 1,
                List.of(
                        new ReportTemplate.Parameter("p1", "区域", ReportTemplate.ParameterType.SINGLE_SELECT,
                                ReportTemplate.ParameterValueType.STRING, false,
                                new ReportTemplate.OptionSource(2, 202), null),
                        new ReportTemplate.Parameter("p2", "同来源字段", ReportTemplate.ParameterType.MULTI_SELECT,
                                ReportTemplate.ParameterValueType.STRING, false,
                                new ReportTemplate.OptionSource(9, 99), null),
                        new ReportTemplate.Parameter("p3", "月份", ReportTemplate.ParameterType.MONTH,
                                null, false, null, null)),
                List.of(),
                List.of(new ReportTemplate.Source("s1", "订单", 9, List.of())),
                List.of());

        assertThat(TemplateUsage.datasetIds(withParams)).containsExactly(2L, 9L);
        assertThat(TemplateUsage.fields(withParams)).containsExactlyInAnyOrder(
                new FieldRef(2, 202), new FieldRef(9, 99));
    }
}
