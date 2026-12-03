package org.aibi.query.plan;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.QueryIr;
import org.aibi.query.sql.SqlGenerator;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sql.render.SqlRenderer;
import org.springframework.stereotype.Component;

/** The small builder of ADR-003: {@link IrToAst}, then {@link SqlRenderer} with the datasource's dialect. */
@Component
public class AstSqlGenerator implements SqlGenerator {

    @Override
    public RenderedSql generate(QueryIr ir, DatabaseKind kind) {
        Dialect dialect = Dialect.forKind(kind);
        return SqlRenderer.render(IrToAst.convert(ir), dialect);
    }
}
