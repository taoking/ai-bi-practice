package org.aibi.chart.api;

import java.time.Instant;
import java.util.List;

import org.aibi.query.result.QueryResult;

public interface ChartFiles {

    /** Writes a saved chart's result as .xlsx. Notes go below the query time. The caller must audit before delivery. */
    ChartFile write(ChartSnapshot chart, QueryResult result, Instant fetchedAt, List<String> notes);
}
