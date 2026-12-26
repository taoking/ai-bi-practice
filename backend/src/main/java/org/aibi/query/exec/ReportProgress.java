package org.aibi.query.exec;

import java.util.List;

import org.aibi.query.result.ReportRows;
import org.aibi.query.sql.render.RenderedSql;

/**
 * Told by {@link QueryExecutor#executeReport} how far it has got, so that the caller knows what ran and what an exception
 * is about. Sources are positions in the list the executor was given.
 */
public interface ReportProgress {

    /**
     * A statement is about to run. Exceptions are about it until the next call.
     *
     * @param source the one it counts for
     * @param reads  every source it reads
     */
    void running(int source, List<Integer> reads, RenderedSql sql);

    /** All levels of a source have been read. Exceptions are about the source, but none of its statements in particular. */
    void matching(int source);

    /** A source is complete, apart from the numbers of the groups it shares with others. */
    void read(int source, ReportRows rows);
}
