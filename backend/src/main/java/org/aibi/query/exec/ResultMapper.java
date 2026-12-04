package org.aibi.query.exec;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.Projection;

/**
 * Reads one cell of the current row as the Java value of its system type (架构 §2.6.2 step 6, §2.8.2, US-24);
 * {@link JdbcResultMapper} is the implementation.
 */
public interface ResultMapper {

    /**
     * @param index  1-based column index
     * @param column what the projection produces in this column: type and {@code tzAware}
     * @param kind   the datasource's database: time-zone aware values are read differently (架构 §2.8.2)
     * @param zone   the datasource's time zone, which is also the session's; time-zone aware values are returned
     *               in it
     */
    Object read(ResultSet rs, int index, Projection.Output column, DatabaseKind kind, ZoneId zone)
            throws SQLException;
}
