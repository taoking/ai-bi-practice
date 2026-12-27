package org.aibi.query.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.SortKey;
import org.aibi.query.ir.Source;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sqlguard.SqlGuard;
import org.junit.jupiter.api.Test;

/** The statements across the sources of a report as text (架构 §2.6.7); {@code ReportSourcesQueryIT} runs them. */
class KeyAlignmentSqlTest {

    private static KeyAlignment.Member member(int position, Source source, String column, String filterValue) {
        ColumnRef ref = ColumnRef.of(column, DataType.STRING);
        Condition filter = filterValue == null ? Condition.none()
                : new Condition.Compare(ref, Condition.Operator.NE, filterValue);
        return new KeyAlignment.Member(position, "s" + position,
                new QueryIr(1, source, Projection.AllColumns.INSTANCE, filter, List.of(), 10), ref);
    }

    private static List<KeyAlignment> alignments(DatabaseKind kind) {
        return List.of(new KeyAlignment("a3", SortKey.Direction.DESC, List.of(
                member(0, new Source.Table("s", "regions"), "we\"i`rd", "p0"),
                member(1, new Source.SqlDataset(new SqlGuard().validate("SELECT region FROM s.orders", kind)), "region", null),
                member(2, new Source.Table("s", "orders"), "region", "p2"))));
    }

    @Test
    void postgres() {
        List<KeyAlignment> alignments = alignments(DatabaseKind.POSTGRESQL);

        RenderedSql match = KeyAlignmentSql.match(alignments.getFirst().members(), SortKey.Direction.DESC, true, 30,
                DatabaseKind.POSTGRESQL);

        String rank = "DENSE_RANK() OVER (ORDER BY \"v\" DESC NULLS LAST)";
        assertThat(match.sql()).isEqualTo("SELECT \"src\", \"local_no\", " + rank + " AS \"no\" FROM ("
                + "SELECT 0 AS \"src\", CAST(\"v\" AS text) AS \"v\", " + rank + " AS \"local_no\" FROM (SELECT \"we\"\"i`rd\""
                + " AS \"v\" FROM \"s\".\"regions\" WHERE \"we\"\"i`rd\" <> ? GROUP BY \"we\"\"i`rd\") AS \"g\""
                + " UNION ALL SELECT 1 AS \"src\", CAST(\"v\" AS text) AS \"v\", " + rank + " AS \"local_no\" FROM"
                + " (SELECT \"region\" AS \"v\" FROM (SELECT region FROM s.orders) AS \"t\" GROUP BY \"region\") AS \"g\""
                + " UNION ALL SELECT 2 AS \"src\", CAST(\"v\" AS text) AS \"v\", " + rank + " AS \"local_no\" FROM"
                + " (SELECT \"region\" AS \"v\" FROM \"s\".\"orders\" WHERE \"region\" <> ? GROUP BY \"region\") AS \"g\""
                + ") AS \"u\" ORDER BY \"src\", \"local_no\" LIMIT 31");
        assertThat(match.params()).containsExactly("p0", "p2");
        assertThat(KeyAlignmentSql.match(alignments.getFirst().members(), SortKey.Direction.ASC, false, 30,
                DatabaseKind.POSTGRESQL).sql()).doesNotContain("CAST", "DESC").contains("SELECT 0 AS \"src\", \"v\" AS \"v\"");

        RenderedSql rules = KeyAlignmentSql.rules(alignments, DatabaseKind.POSTGRESQL);
        assertThat(rules.sql()).contains("FROM (SELECT (SELECT \"we\"\"i`rd\" FROM \"s\".\"regions\" WHERE \"we\"\"i`rd\" <> ?"
                + " LIMIT 0) AS v) AS q UNION ALL SELECT 1, ");
        assertThat(rules.params()).containsExactly("p0", "p2");
    }

    @Test
    void mysqlAndMariaDb() {
        for (DatabaseKind kind : List.of(DatabaseKind.MYSQL, DatabaseKind.MARIADB)) {
            List<KeyAlignment> alignments = alignments(kind);

            RenderedSql rules = KeyAlignmentSql.rules(alignments, kind);
            assertThat(rules.sql()).isEqualTo("SELECT 0 AS `key_no`, (SELECT COLLATION(`we\"i``rd`) FROM `s`.`regions` WHERE"
                    + " `we\"i``rd` <> ? LIMIT 1) AS `rule` UNION ALL SELECT 1 AS `key_no`, (SELECT COLLATION(`region`) FROM"
                    + " (SELECT region FROM s.orders) AS `t` LIMIT 1) AS `rule` UNION ALL SELECT 2 AS `key_no`,"
                    + " (SELECT COLLATION(`region`) FROM `s`.`orders` WHERE `region` <> ? LIMIT 1) AS `rule`"
                    + " ORDER BY `key_no`");
            assertThat(rules.params()).containsExactly("p0", "p2");
            assertThat(KeyAlignmentSql.match(alignments.getFirst().members(), SortKey.Direction.ASC, false, 30, kind).sql())
                    .startsWith("SELECT `src`, `local_no`, DENSE_RANK() OVER (ORDER BY `v` IS NULL, `v` ASC) AS `no` FROM (SELECT 0")
                    .endsWith(") AS `u` ORDER BY `src`, `local_no` LIMIT 31");
        }
    }
}
