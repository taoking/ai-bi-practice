package org.aibi.query;

import java.util.ArrayList;
import java.util.List;

import org.aibi.query.exec.ReportProgress;
import org.aibi.query.request.QueryContext;
import org.aibi.query.result.ReportRows;
import org.aibi.query.sql.render.RenderedSql;

/**
 * Follows the statements of a report for its log lines: one per source (架构 §2.6.7). A statement that reads several
 * sources counts for the owner of the group it is about. Each source gets the time of its own statements, so that they add
 * up to that of the report; the wait for a connection goes to the first.
 */
final class ReportLog implements ReportProgress {

    private static final class Entry {
        final QueryService.ReportPlan plan;
        /** Those that have been started. */
        final List<RenderedSql> statements = new ArrayList<>();
        long nanos;
        /** Position in {@link #statements}, from 1; 0 for none in particular. */
        int current;
        ReportRows rows;

        Entry(QueryService.ReportPlan plan) {
            this.plan = plan;
            this.nanos = plan.nanos();
        }

        RenderedSql sql(int index) {
            // Without a connection nothing has run, but the first one is still the best to tell the report by.
            return statements.isEmpty() ? plan.source().statements().getFirst().sql()
                    : statements.get(Math.max(index - 1, 0));
        }

        /** As if everything had happened without a break. */
        long started() {
            return System.nanoTime() - nanos;
        }
    }

    private final QueryContext ctx;
    private final List<Entry> entries;
    private int source;
    private List<Integer> reads = List.of(0);
    private long since = System.nanoTime();

    ReportLog(QueryContext ctx, List<QueryService.ReportPlan> plans) {
        this.ctx = ctx;
        this.entries = plans.stream().map(Entry::new).toList();
    }

    @Override
    public void running(int source, List<Integer> reads, RenderedSql sql) {
        Entry entry = moveTo(source);
        entry.statements.add(sql);
        entry.current = entry.statements.size();
        this.reads = reads;
    }

    @Override
    public void matching(int source) {
        moveTo(source).current = 0;
        this.reads = List.of(source);
    }

    @Override
    public void read(int source, ReportRows rows) {
        entries.get(source).rows = rows;
    }

    private Entry moveTo(int next) {
        long now = System.nanoTime();
        entries.get(source).nanos += now - since;
        since = now;
        source = next;
        return entries.get(next);
    }

    /** The sources that the last statement read. */
    List<QueryService.ReportPlan> reads() {
        return reads.stream().map(i -> entries.get(i).plan).toList();
    }

    void executed() {
        moveTo(source);
        entries.forEach(this::executed);
    }

    /** Sources that were complete are logged as such, those not begun not at all. */
    void failed(RuntimeException e) {
        Entry failed = moveTo(source);
        for (Entry entry : entries) {
            if (entry == failed) {
                QueryService.ReportPlan plan = entry.plan;
                QueryService.logFailed(ctx, plan.datasource().id(), plan.source().source(), plan.dataset().id(),
                        entry.started(), e, entry.sql(entry.current),
                        " statementIndex=" + entry.current + QueryService.reportId(ctx));
            } else if (entry.rows != null) {
                executed(entry);
            }
        }
    }

    private void executed(Entry entry) {
        QueryService.ReportPlan plan = entry.plan;
        int rowCount = entry.rows.levels().stream().mapToInt(level -> level.rows().size()).sum();
        QueryService.logExecuted(ctx, plan.datasource().id(), plan.source().source(), plan.dataset().id(), entry.started(),
                rowCount, false, entry.sql(1), QueryService.statementFields(entry.statements.size(),
                        entry.statements.stream().skip(1)) + QueryService.reportId(ctx));
    }
}
