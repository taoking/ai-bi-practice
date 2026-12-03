package org.aibi.query.policy;

import org.aibi.query.ir.QueryIr;
import org.aibi.query.request.QueryContext;

/**
 * The permission rewrite point (ADR-002 rule 3, 架构 §2.6.2 step 3): every query of every endpoint passes
 * through {@link #apply} exactly once, between building the IR and generating SQL. v1 returns the IR unchanged
 * ({@link NoopQueryPolicy}); row-level access (CR-001) will add filters here with
 * {@link QueryIr#withAddedFilter}.
 */
public interface QueryPolicy {

    /**
     * @return the IR to run, never {@code null}; it must keep the datasource of {@code ir}
     */
    QueryIr apply(QueryIr ir, QueryContext ctx);
}
