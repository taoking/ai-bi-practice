package org.aibi.query.exec;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;

import org.aibi.query.ir.Projection;

/**
 * Reads one cell of the current row as the Java value of its system type (架构 §2.6.2 step 6, US-24). #96
 * completes it ({@code ResultMapper} of 架构 §2.8.2); {@link BasicResultMapper} is the skeleton's version.
 */
public interface ResultMapper {

    /**
     * @param index  1-based column index
     * @param column what the projection produces in this column: type and {@code tzAware}
     * @param zone   the datasource's time zone; time-zone aware values are returned in it
     */
    Object read(ResultSet rs, int index, Projection.Output column, ZoneId zone) throws SQLException;
}
