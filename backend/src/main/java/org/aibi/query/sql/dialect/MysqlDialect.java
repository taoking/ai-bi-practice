package org.aibi.query.sql.dialect;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.sql.ast.OrderItem;

public final class MysqlDialect extends MysqlFamilyDialect {

    public static final MysqlDialect INSTANCE = new MysqlDialect();

    private MysqlDialect() {
    }

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MYSQL;
    }

    /**
     * Under {@code ONLY_FULL_GROUP_BY} MySQL accepts a grouped expression such as {@code DATE(`d`)} in ORDER BY only
     * as a whole: {@code DATE(`d`) IS NULL} fails with 1055, since {@code `d`} itself is not grouped. The null flag
     * therefore wraps it in {@code ANY_VALUE}, which only lifts that check (within a group the expression has one
     * value) and does not aggregate: {@code ANY_VALUE(expression) IS NULL, expression ASC|DESC}.
     */
    @Override
    public String renderGroupedNullsLast(String expression, OrderItem.Direction direction) {
        return "ANY_VALUE(" + expression + ") IS NULL, " + expression + switch (direction) {
            case ASC -> " ASC";
            case DESC -> " DESC";
        };
    }
}
