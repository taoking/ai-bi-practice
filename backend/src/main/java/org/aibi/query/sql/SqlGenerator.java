package org.aibi.query.sql;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.sql.render.RenderedSql;

/**
 * IR → SQL (架构 §2.6.2 step 4): the seam between the pipeline and SQL generation, implemented by
 * {@code org.aibi.query.plan.AstSqlGenerator} with the AST, {@code IrToAst} and the dialects of ADR-003.
 */
public interface SqlGenerator {

    /**
     * @param kind the datasource's database type, which picks the dialect
     * @throws UnsupportedOperationException for IR shapes the generator does not handle yet: SQL datasets until
     *                                       Sprint 4, v2 metric references
     */
    RenderedSql generate(QueryIr ir, DatabaseKind kind);
}
