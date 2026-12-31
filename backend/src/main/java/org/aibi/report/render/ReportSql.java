package org.aibi.report.render;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.aibi.query.result.GeneratedReportSql;
import org.aibi.query.result.GeneratedSqlParam;
import org.aibi.report.template.ReportTemplate;

/**
 * The SQL that a report would run (openapi {@code ReportSql}, PRD US-94, 架构 §2.6.8): {@link GeneratedReportSql} by the
 * sources of the template, with the cells by their position.
 *
 * @param limit the most rows a statement may have
 */
public record ReportSql(int limit, List<Source> sources, List<Alignment> alignments) {

    private static final Comparator<Cell> BY_POSITION = Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column);

    public ReportSql {
        sources = List.copyOf(sources);
        alignments = List.copyOf(alignments);
    }

    /** @param statements in the order they run, empty when no cell uses the source */
    public record Source(String sourceId, String name, long datasourceId, String datasourceType, String timezone,
            List<Statement> statements) {

        public Source {
            statements = List.copyOf(statements);
        }
    }

    /**
     * @param groupCells what it is grouped by, outermost first
     * @param cells      what it reads, by row and column; empty when it only reads what groups there are
     */
    public record Statement(GeneratedReportSql.Kind kind, List<Cell> groupCells, List<Cell> cells, String sql,
            List<GeneratedSqlParam> params, String sqlSha256) {

        public Statement {
            groupCells = List.copyOf(groupCells);
            cells = List.copyOf(cells);
            params = List.copyOf(params);
        }

        /** Leaves SQL text and bind values out: neither may reach logs or exception messages (PRD §2.9, CR-004). */
        @Override
        public String toString() {
            return "Statement[kind=" + kind + ", length=" + sql.length() + ", params=" + params.size() + "]";
        }
    }

    /** A cell of the template. */
    public record Cell(String cellId, int row, int column) {
    }

    /** @param sourceIds that of the group first */
    public record Alignment(Cell groupCell, List<String> sourceIds) {

        public Alignment {
            sourceIds = List.copyOf(sourceIds);
        }
    }

    /** @param generated for all sources of {@code template} */
    static ReportSql of(ReportTemplate template, GeneratedReportSql generated) {
        Map<String, Cell> cells = new HashMap<>(template.cells().size() * 2);
        template.cells().forEach(cell -> cells.put(cell.id(), new Cell(cell.id(), cell.row(), cell.column())));
        // Stable: within a datasource the sources stay in the order of the template.
        List<Source> sources = template.sources().stream().map(source -> {
            GeneratedReportSql.Datasource datasource = generated.datasources().get(source.datasetId());
            return new Source(source.id(), source.name(), datasource.id(), datasource.type(), datasource.timezone(),
                    generated.statements().getOrDefault(source.id(), List.of()).stream()
                            .map(statement -> statement(statement, cells)).toList());
        }).sorted(Comparator.comparingLong(Source::datasourceId)).toList();
        return new ReportSql(generated.limit(), sources, generated.alignments().stream()
                .map(alignment -> new Alignment(cells.get(alignment.groupKey()), alignment.sourceKeys())).toList());
    }

    private static Statement statement(GeneratedReportSql.Statement statement, Map<String, Cell> cells) {
        return new Statement(statement.kind(), statement.groupKeys().stream().map(cells::get).toList(),
                statement.valueKeys().stream().map(cells::get).sorted(BY_POSITION).toList(), statement.sql(),
                statement.params(), statement.sqlSha256());
    }
}
