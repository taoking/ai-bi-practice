package org.aibi.query.sql;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.sql.render.RenderedSql;

/**
 * IR → SQL (架构 §2.6.2 step 4): the seam between the pipeline and SQL generation. #94 implements it with the
 * AST, {@code IrToAst} and the dialects of ADR-003; until then {@link BasicSqlGenerator} covers a PG subset.
 */
public interface SqlGenerator {

    /**
     * @param kind the datasource's database type, which picks the dialect
     * @throws UnsupportedOperationException for IR shapes or databases the generator does not handle yet
     */
    RenderedSql generate(QueryIr ir, DatabaseKind kind);
}
