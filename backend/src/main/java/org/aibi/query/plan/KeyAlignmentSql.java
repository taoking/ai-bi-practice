package org.aibi.query.plan;

import java.util.List;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.ir.KeyAlignment;
import org.aibi.query.ir.SortKey;
import org.aibi.query.sql.ast.Expr;
import org.aibi.query.sql.ast.KeyColumn;
import org.aibi.query.sql.ast.KeyMatch;
import org.aibi.query.sql.ast.KeyRules;
import org.aibi.query.sql.ast.OrderItem;
import org.aibi.query.sql.dialect.Dialect;
import org.aibi.query.sql.render.RenderedSql;
import org.aibi.query.sql.render.SqlRenderer;

/**
 * The statements that read several sources of a report at once (架构 §2.6.7). Each part comes from the IR of its source
 * after {@code QueryPolicy}, as the levels do.
 */
public final class KeyAlignmentSql {

    private KeyAlignmentSql() {
    }

    /** {@link KeyRules} for every member of every alignment, in this order. */
    public static RenderedSql rules(List<KeyAlignment> alignments, DatabaseKind kind) {
        return SqlRenderer.render(new KeyRules(alignments.stream().flatMap(a -> a.members().stream())
                .map(KeyAlignmentSql::key).toList()), Dialect.forKind(kind));
    }

    /**
     * {@link KeyMatch} for the groups of {@code members}.
     *
     * @param limit one more row is asked for, as by {@link IrToAst}
     */
    public static RenderedSql match(List<KeyAlignment.Member> members, SortKey.Direction direction, boolean asText,
            int limit, DatabaseKind kind) {
        return SqlRenderer.render(new KeyMatch(members.stream().map(KeyAlignmentSql::key).toList(),
                direction == SortKey.Direction.ASC ? OrderItem.Direction.ASC : OrderItem.Direction.DESC, asText,
                Math.addExact(limit, 1)), Dialect.forKind(kind));
    }

    private static KeyColumn key(KeyAlignment.Member member) {
        return new KeyColumn(IrToAst.from(member.base().source()), IrToAst.predicate(member.base().filter()),
                new Expr.Column(member.column().name()));
    }
}
