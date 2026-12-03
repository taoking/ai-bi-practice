package org.aibi.query.policy;

import org.aibi.query.ir.QueryIr;
import org.aibi.query.request.QueryContext;
import org.springframework.stereotype.Component;

/** v1 policy: no restrictions, the IR is returned as it is (ADR-002 rule 3). */
@Component
public class NoopQueryPolicy implements QueryPolicy {

    @Override
    public QueryIr apply(QueryIr ir, QueryContext ctx) {
        return ir;
    }
}
