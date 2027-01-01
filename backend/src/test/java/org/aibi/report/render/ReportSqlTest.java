package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;
import java.util.Map;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.GeneratedReportSql.Kind;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.report.template.ReportTemplate;
import org.aibi.report.template.ReportTemplate.Cell;
import org.aibi.report.template.ReportTemplate.Parent;
import org.aibi.report.template.ReportTemplate.Source;
import org.aibi.report.template.ReportTemplate.Text;
import org.aibi.report.template.ReportTooLargeDetails;
import org.junit.jupiter.api.Test;

/** The order of what is shown (openapi {@code ReportSql}) and how much of it. */
class ReportSqlTest {

    private static final ReportTemplate TEMPLATE = new ReportTemplate(1, 3, 3,
            List.of(new Source("far", "外部", 3, List.of()), new Source("idle", "备用", 2, List.of()),
                    new Source("near", "本月", 1, List.of())),
            List.of(cell("a1", 1, 1), cell("b1", 1, 2), cell("a2", 2, 1), cell("c2", 2, 3)));

    private static Cell cell(String id, int row, int column) {
        return new Cell(id, row, column, null, Parent.AUTO, new Text(id, List.of()));
    }

    private static GeneratedReportSql.Statement statement(Kind kind, List<String> groups, List<String> values, String sql) {
        return new GeneratedReportSql.Statement(kind, groups, values, sql,
                List.of(new GeneratedSqlParam(1, DataType.STRING, "secret")), "0123456789abcdef");
    }

    @Test
    void sourcesByDatasourceThenAsInTheTemplateAndCellsByTheirPosition() {
        GeneratedReportSql generated = new GeneratedReportSql(500,
                Map.of(1L, new GeneratedReportSql.Datasource(7, "MYSQL", "Asia/Shanghai"),
                        2L, new GeneratedReportSql.Datasource(7, "MYSQL", "Asia/Shanghai"),
                        3L, new GeneratedReportSql.Datasource(8, "POSTGRESQL", "UTC")),
                Map.of("near", List.of(statement(Kind.UNIQUE_VALUE, List.of("c2", "b1"), List.of("a1"), "first"),
                                statement(Kind.DETAIL, List.of(), List.of("a2", "c2", "b1", "a1"), "second")),
                        "far", List.of(statement(Kind.AGGREGATES, List.of("a1"), List.of(), "third"))),
                List.of(new GeneratedReportSql.Alignment("b1", List.of("near", "idle"))));

        ReportSql shown = ReportSql.of(TEMPLATE, generated);

        ReportSql.Cell a1 = new ReportSql.Cell("a1", 1, 1);
        ReportSql.Cell b1 = new ReportSql.Cell("b1", 1, 2);
        ReportSql.Cell a2 = new ReportSql.Cell("a2", 2, 1);
        ReportSql.Cell c2 = new ReportSql.Cell("c2", 2, 3);
        List<GeneratedSqlParam> params = List.of(new GeneratedSqlParam(1, DataType.STRING, "secret"));
        assertThat(shown).isEqualTo(new ReportSql(500, List.of(
                new ReportSql.Source("idle", "备用", 7, "MYSQL", "Asia/Shanghai", List.of()),
                new ReportSql.Source("near", "本月", 7, "MYSQL", "Asia/Shanghai", List.of(
                        // The groups stay as they are nested.
                        new ReportSql.Statement(Kind.UNIQUE_VALUE, List.of(c2, b1), List.of(a1), "first", params,
                                "0123456789abcdef"),
                        new ReportSql.Statement(Kind.DETAIL, List.of(), List.of(a1, b1, a2, c2), "second", params,
                                "0123456789abcdef"))),
                new ReportSql.Source("far", "外部", 8, "POSTGRESQL", "UTC", List.of(
                        new ReportSql.Statement(Kind.AGGREGATES, List.of(a1), List.of(), "third", params,
                                "0123456789abcdef")))),
                List.of(new ReportSql.Alignment(b1, List.of("near", "idle")))));
        assertThat(shown.toString()).doesNotContain("secret", "first", "second", "third");
    }

    @Test
    void theTextIsLimitedInAll() {
        SqlTextBudget budget = new SqlTextBudget();
        budget.accept(999_999);
        budget.accept(1);

        ApiException refused = catchThrowableOfType(ApiException.class, () -> budget.accept(1));

        assertThat(refused.code()).isEqualTo(ErrorCode.REPORT_TOO_LARGE);
        assertThat(refused).hasMessage("SQL 和参数值太长，合计最多 1,000,000 个字符，不能显示。请减少多选参数选中的值，或减少筛选条件");
        assertThat(refused.details()).isEqualTo(new ReportTooLargeDetails(
                ReportTooLargeDetails.Limit.SQL_TEXT_LENGTH, 1_000_000, null));
    }
}
