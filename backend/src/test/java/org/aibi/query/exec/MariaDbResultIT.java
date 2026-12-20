package org.aibi.query.exec;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.time.ZoneOffset;
import java.util.ArrayList;

import org.aibi.datasource.SampleMariaDb;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.Projection;
import org.aibi.query.result.InferredColumn;
import org.junit.jupiter.api.Test;

class MariaDbResultIT {

    @Test
    void driverTypesAndValues() throws Exception {
        try (var c = SampleMariaDb.admin(); var s = c.createStatement()) {
            s.execute("""
                    CREATE TEMPORARY TABLE probe(
                        a TINYINT(1), b TINYINT(1) UNSIGNED, c BIT(1), d BIT(8), e BIGINT UNSIGNED,
                        f YEAR, g JSON, h LONGTEXT, i UUID, j INET4, k INET6, l INT, m INT UNSIGNED,
                        n CHAR(15), o CHAR(39))
                    """);
            s.execute("""
                    INSERT INTO probe VALUES (1,255,1,2,18446744073709551615,2026,'{}','text',
                        UUID(),'127.0.0.1','::1',-1,4294967295,'a','b')
                    """);
            try (var rs = s.executeQuery("SELECT * FROM probe")) {
                var meta = rs.getMetaData();
                var columns = ResultSetTypeMapper.inferColumns(meta, DatabaseKind.MARIADB);
                assertThat(columns).extracting(InferredColumn::dbType).containsExactly(
                        "BOOLEAN", "BOOLEAN", "BIT", "BIT", "BIGINT UNSIGNED", "YEAR", "JSON", "LONGTEXT",
                        "uuid", "CHAR", "CHAR", "INTEGER", "INTEGER UNSIGNED", "CHAR", "CHAR");
                var precisions = new ArrayList<Integer>();
                var mapper = new JdbcResultMapper();
                var values = new ArrayList<>();
                assertThat(rs.next()).isTrue();
                for (var column : columns) {
                    precisions.add(meta.getPrecision(column.ordinal()));
                    var output = new Projection.Output(column.columnName(), null, null, column.dataType(),
                            column.tzAware(), null, null);
                    values.add(mapper.read(rs, column.ordinal(), output, DatabaseKind.MARIADB, ZoneOffset.UTC));
                }
                assertThat(precisions).containsExactly(1, 1, 1, 8, 20, 4, 0, 0, 36, 15, 39, 10, 10, 15, 39);
                assertThat(values).containsExactly(true, 255L, true, null, new BigInteger("18446744073709551615"),
                        2026L, "{}", "text", null, null, null, -1L, 4294967295L, "a", "b");
            }
        }
    }
}
