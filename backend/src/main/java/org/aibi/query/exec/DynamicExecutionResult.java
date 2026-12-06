package org.aibi.query.exec;

import java.util.List;

import org.aibi.query.result.InferredColumn;

/**
 * Output of a dynamic-schema query execution (SQL dry-run and SQL field inference): the columns inferred from
 * {@code ResultSetMetaData} together with up to {@code limit} mapped rows and the truncation flag.
 */
public record DynamicExecutionResult(List<InferredColumn> columns, List<List<Object>> rows, boolean truncated) {

    public DynamicExecutionResult {
        columns = List.copyOf(columns);
        rows = List.copyOf(rows);
    }
}
