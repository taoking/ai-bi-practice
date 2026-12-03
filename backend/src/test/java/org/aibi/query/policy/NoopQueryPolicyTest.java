package org.aibi.query.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.aibi.common.security.Role;
import org.aibi.query.ir.ColumnRef;
import org.aibi.query.ir.Condition;
import org.aibi.query.ir.Projection;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.ir.Source;
import org.aibi.query.request.QueryContext;
import org.aibi.query.request.QueryEntry;
import org.aibi.query.result.DataType;
import org.junit.jupiter.api.Test;

class NoopQueryPolicyTest {

    @Test
    void v1ReturnsTheIrUnchanged() {
        QueryIr ir = new QueryIr(1, new Source.Table("s", "t"),
                new Projection.Detail(List.of(ColumnRef.of("c", DataType.STRING))), Condition.none(), List.of(), 10);

        for (Role role : Role.values()) {
            assertThat(new NoopQueryPolicy().apply(ir, new QueryContext(1, role, QueryEntry.CHART_DATA))).isSameAs(ir);
        }
    }
}
