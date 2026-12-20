package org.aibi.query.sqlguard;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.AnyComparisonExpression;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.DateUnitExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExtractExpression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.TimeValue;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.TimezoneExpression;
import net.sf.jsqlparser.expression.TrimFunction;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.WindowDefinition;
import net.sf.jsqlparser.expression.WindowElement;
import net.sf.jsqlparser.expression.WindowOffset;
import net.sf.jsqlparser.expression.WindowRange;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Concat;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Modulo;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression;
import net.sf.jsqlparser.expression.operators.relational.IsDistinctExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NamedExpressionList;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.Distinct;
import net.sf.jsqlparser.statement.select.ExceptOp;
import net.sf.jsqlparser.statement.select.Fetch;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.IntersectOp;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.LateralSubSelect;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.Offset;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperation;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableFunction;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.UnionOp;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.select.WithItem;
import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.datasource.api.DatabaseKind;

/**
 * Layer 3 AST statement, clause, table/schema, and expression node whitelist (ADR-006 §4.5–4.7).
 *
 * <p>Every node type is checked against explicit class whitelists (exact class match, fail-closed).
 * Any unlisted expression node, forbidden clause ({@code INTO}, {@code INTO OUTFILE/DUMPFILE},
 * {@code FOR UPDATE/SHARE/...}), non-SELECT statement/CTE, unqualified PG table, system schema
 * table, or non-whitelisted function is rejected with 422 {@code SQL_NOT_ALLOWED}.
 */
final class NodeWhitelist {

    /**
     * Exact JSqlParser 5.4 {@link Expression} classes permitted inside SELECT queries (ADR-006 §4.5).
     * Every class listed here is explicitly handled in {@link #validateExpression}.
     */
    static final Set<Class<? extends Expression>> ALLOWED_EXPRESSION_TYPES = Set.of(
            // Column references and select star
            Column.class,
            AllColumns.class,
            AllTableColumns.class,
            // Literals
            LongValue.class,
            DoubleValue.class,
            StringValue.class,
            NullValue.class,
            BooleanValue.class,
            DateValue.class,
            TimeValue.class,
            TimestampValue.class,
            DateTimeLiteralExpression.class,
            // Arithmetic and string concatenation
            Addition.class,
            Subtraction.class,
            Multiplication.class,
            Division.class,
            Modulo.class,
            Concat.class,
            SignedExpression.class,
            // Comparisons
            EqualsTo.class,
            NotEqualsTo.class,
            GreaterThan.class,
            GreaterThanEquals.class,
            MinorThan.class,
            MinorThanEquals.class,
            // Boolean logic and grouping
            AndExpression.class,
            OrExpression.class,
            NotExpression.class,
            // Predicates and expression lists
            InExpression.class,
            ExpressionList.class,
            ParenthesedExpressionList.class,
            NamedExpressionList.class,
            Between.class,
            LikeExpression.class,
            IsNullExpression.class,
            IsBooleanExpression.class,
            IsDistinctExpression.class,
            ExistsExpression.class,
            AnyComparisonExpression.class,
            // Conditional
            CaseExpression.class,
            WhenClause.class,
            // Casts and temporal expressions
            CastExpression.class,
            ExtractExpression.class,
            IntervalExpression.class,
            DateUnitExpression.class,
            TimezoneExpression.class,
            TimeKeyExpression.class,
            // Functions, window functions, ordered-set aggregates
            TrimFunction.class,
            Function.class,
            AnalyticExpression.class,
            // Subqueries
            ParenthesedSelect.class,
            PlainSelect.class,
            SetOperationList.class
    );

    private static final Set<String> MYSQL_SYSTEM_SCHEMAS = Set.of(
            "mysql", "information_schema", "performance_schema", "sys");

    /** Aligned with ADR-006 §4.7 date/time whitelist (no current_time). */
    private static final Set<String> ALLOWED_TIME_KEYS = Set.of(
            "current_date", "current_timestamp");

    /**
     * SQL-standard niladic session functions parsed as bare {@link Column} nodes by JSqlParser 5.4.
     * Rejected when unquoted and unqualified (quoted or table-qualified column references remain allowed).
     */
    private static final Set<String> FORBIDDEN_NILADIC_FUNCTIONS = Set.of(
            "current_user", "session_user", "current_catalog", "current_schema", "current_role");

    private static final Pattern DIGITS_ONLY = Pattern.compile("[0-9]+");

    private NodeWhitelist() {
    }

    static void validateStatement(Statement statement, DatabaseKind kind) {
        Objects.requireNonNull(statement, "statement");
        Objects.requireNonNull(kind, "kind");

        if (!(statement instanceof Select select) || statement instanceof Values || statement instanceof TableStatement) {
            throw notSelect();
        }
        validateSelect(select, kind, Set.of());
    }

    private static void validateSelect(Select select, DatabaseKind kind, Set<String> outerCtes) {
        checkForbiddenSelectClauses(select);

        Set<String> ctes = new HashSet<>(outerCtes);
        if (select.getWithItemsList() != null) {
            // JSqlParser 5.4 sets recursive=true only on the first WithItem of a WITH RECURSIVE list.
            boolean isRecursiveWith = select.getWithItemsList().stream()
                    .anyMatch(item -> item != null && item.isRecursive());
            for (WithItem<?> item : select.getWithItemsList()) {
                validateWithItem(item, kind, ctes, isRecursiveWith);
            }
        }

        if (select instanceof PlainSelect plainSelect) {
            validatePlainSelect(plainSelect, kind, ctes);
        } else if (select instanceof SetOperationList setOpList) {
            validateSetOperationList(setOpList, kind, ctes);
        } else if (select instanceof ParenthesedSelect parenthesedSelect) {
            // Includes LateralSubSelect
            validateParenthesedSelect(parenthesedSelect, kind, ctes);
        } else {
            throw forbiddenNode();
        }

        validateOrderBy(select.getOrderByElements(), kind, ctes);
        validateLimit(select.getLimit(), kind, ctes);
        validateOffset(select.getOffset(), kind, ctes);
        validateFetch(select.getFetch(), kind, ctes);
    }

    private static void checkForbiddenSelectClauses(Select select) {
        if (select.getForUpdate() != null
                || select.getForMode() != null
                || select.getForClause() != null
                || select.getForUpdateTable() != null
                || (select.getForUpdateTables() != null && !select.getForUpdateTables().isEmpty())
                || select.getWait() != null
                || select.isNoWait()
                || select.isSkipLocked()) {
            throw forbiddenClause();
        }
        if (select.getIsolation() != null
                || select.getMySqlProcedureAnalyse() != null
                || select.getOption() != null
                || select.getPivot() != null
                || select.getUnPivot() != null
                || (select.getInterpolate() != null && !select.getInterpolate().isEmpty())
                || select.isOracleSiblings()
                || select.getLimitBy() != null) {
            throw forbiddenNode();
        }
    }

    private static void validateWithItem(WithItem<?> item, DatabaseKind kind, Set<String> ctes,
            boolean isRecursiveWith) {
        if (item == null
                || item.getWithFunctionDeclaration() != null
                || !(item.getStatement() instanceof ParenthesedSelect cteSelect)) {
            throw notSelect();
        }
        if (item.getCycleClause() != null || item.getSearchClause() != null) {
            throw forbiddenNode();
        }
        if (item.getWithItemList() != null) {
            for (SelectItem<?> colItem : item.getWithItemList()) {
                validateExpression(colItem.getExpression(), kind, ctes);
            }
        }
        String cteName = item.getAliasName() != null ? normalizeCteName(item.getAliasName(), kind) : null;
        if (isRecursiveWith && cteName != null) {
            ctes.add(cteName);
        }
        validateSelect(cteSelect, kind, ctes);
        if (cteName != null) {
            ctes.add(cteName);
        }
    }

    private static void validatePlainSelect(PlainSelect ps, DatabaseKind kind, Set<String> ctes) {
        if ((ps.getIntoTables() != null && !ps.getIntoTables().isEmpty())
                || ps.getIntoTempTable() != null
                || ps.getMySqlSelectIntoClause() != null
                || ps.getForXmlPath() != null) {
            throw forbiddenClause();
        }
        if (ps.getPreWhere() != null
                || ps.getQualify() != null
                || ps.getOracleHierarchical() != null
                || ps.getOracleHint() != null
                || ps.getPreferringClause() != null
                || ps.getFirst() != null
                || ps.getSkip() != null
                || ps.getTop() != null
                || ps.getKsqlWindow() != null
                || ps.getOptimizeFor() != null
                || ps.getBigQuerySelectQualifier() != null
                || (ps.getEmitMode() != null && ps.getEmitMode() != PlainSelect.EmitMode.NONE)
                || ps.getSampleClause() != null
                || (ps.getLateralViews() != null && !ps.getLateralViews().isEmpty())
                || (ps.getSettings() != null && !ps.getSettings().isEmpty())
                || ps.getMySqlSqlCacheFlag() != null
                || ps.isEmitChanges()
                || ps.isUseWithNoLog()
                || ps.isUsingFinal()
                || ps.getMySqlHintStraightJoin()
                || ps.getMySqlSqlCalcFoundRows()) {
            throw forbiddenNode();
        }

        Distinct distinct = ps.getDistinct();
        if (distinct != null && distinct.getOnSelectItems() != null) {
            for (SelectItem<?> item : distinct.getOnSelectItems()) {
                validateExpression(item.getExpression(), kind, ctes);
            }
        }

        if (ps.getSelectItems() != null) {
            for (SelectItem<?> item : ps.getSelectItems()) {
                validateExpression(item.getExpression(), kind, ctes);
            }
        }

        if (ps.getFromItem() != null) {
            validateFromItem(ps.getFromItem(), kind, ctes);
        }

        if (ps.getJoins() != null) {
            for (Join join : ps.getJoins()) {
                validateJoin(join, kind, ctes);
            }
        }

        if (ps.getWhere() != null) {
            validateExpression(ps.getWhere(), kind, ctes);
        }

        validateGroupBy(ps.getGroupBy(), kind, ctes);

        if (ps.getHaving() != null) {
            validateExpression(ps.getHaving(), kind, ctes);
        }

        if (ps.getWindowDefinitions() != null) {
            for (WindowDefinition wd : ps.getWindowDefinitions()) {
                validateWindowDefinition(wd, kind, ctes);
            }
        }
    }

    private static void validateSetOperationList(SetOperationList setOpList, DatabaseKind kind, Set<String> ctes) {
        if (setOpList.getSampleClause() != null) {
            throw forbiddenNode();
        }
        if (setOpList.getOperations() != null) {
            for (SetOperation op : setOpList.getOperations()) {
                if (!(op instanceof UnionOp || op instanceof IntersectOp || op instanceof ExceptOp)) {
                    throw forbiddenNode();
                }
            }
        }
        if (setOpList.getSelects() != null) {
            for (Select branch : setOpList.getSelects()) {
                if (branch instanceof Values || branch instanceof TableStatement) {
                    throw forbiddenNode();
                }
                validateSelect(branch, kind, ctes);
            }
        }
    }

    private static void validateParenthesedSelect(ParenthesedSelect ps, DatabaseKind kind, Set<String> ctes) {
        if (ps.getPivot() != null || ps.getUnPivot() != null || ps.getSampleClause() != null) {
            throw forbiddenNode();
        }
        Select inner = ps.getSelect();
        if (inner == null || inner instanceof Values || inner instanceof TableStatement) {
            throw forbiddenNode();
        }
        validateSelect(inner, kind, ctes);
    }

    private static void validateFromItem(FromItem fromItem, DatabaseKind kind, Set<String> ctes) {
        if (fromItem instanceof Table table) {
            validateTable(table, kind, ctes);
        } else if (fromItem instanceof LateralSubSelect lateralSubSelect) {
            validateSelect(lateralSubSelect, kind, ctes);
        } else if (fromItem instanceof ParenthesedSelect parenthesedSelect) {
            validateSelect(parenthesedSelect, kind, ctes);
        } else if (fromItem instanceof ParenthesedFromItem parenthesedFromItem) {
            if (parenthesedFromItem.getPivot() != null
                    || parenthesedFromItem.getUnPivot() != null
                    || parenthesedFromItem.getSampleClause() != null) {
                throw forbiddenNode();
            }
            if (parenthesedFromItem.getFromItem() != null) {
                validateFromItem(parenthesedFromItem.getFromItem(), kind, ctes);
            }
            if (parenthesedFromItem.getJoins() != null) {
                for (Join join : parenthesedFromItem.getJoins()) {
                    validateJoin(join, kind, ctes);
                }
            }
        } else if (fromItem instanceof TableFunction tableFunction) {
            validateTableFunction(tableFunction, kind, ctes);
        } else {
            throw forbiddenNode();
        }
    }

    private static void validateTable(Table table, DatabaseKind kind, Set<String> ctes) {
        if (table.getPivot() != null
                || table.getUnPivot() != null
                || table.getSampleClause() != null
                || table.getIndexHint() != null
                || table.getSqlServerHints() != null
                || table.getTimeTravel() != null
                || table.getTimeTravelStrAfterAlias() != null
                || table.isTableVariable()) {
            throw forbiddenNode();
        }

        String rawSchema = table.getSchemaName();
        String rawDb = table.getDatabaseName();
        String rawName = table.getName();

        if (rawSchema != null) {
            String normalizedSchema = FunctionWhitelist.unquote(rawSchema).toLowerCase(Locale.ROOT);
            if (isSystemSchema(normalizedSchema, kind)) {
                throw new ApiException(
                        ErrorCode.SQL_NOT_ALLOWED,
                        "不允许引用系统 schema 下的表",
                        SqlNotAllowedDetails.of(SqlNotAllowedReason.SYSTEM_SCHEMA_FORBIDDEN));
            }
            if (rawDb != null || (table.getNameParts() != null && table.getNameParts().size() > 2)) {
                // 3+-part table names (catalog.schema.table) are not permitted
                throw forbiddenNode();
            }
            return;
        }

        if (rawDb != null || (table.getNameParts() != null && table.getNameParts().size() > 2)) {
            throw forbiddenNode();
        }

        if (kind == DatabaseKind.POSTGRESQL) {
            String normalizedName = normalizeCteName(rawName, kind);
            if (!ctes.contains(normalizedName)) {
                throw new ApiException(
                        ErrorCode.SQL_NOT_ALLOWED,
                        "表名需要带 schema 前缀",
                        SqlNotAllowedDetails.of(SqlNotAllowedReason.TABLE_SCHEMA_REQUIRED));
            }
        }
    }

    private static boolean isSystemSchema(String normalizedSchema, DatabaseKind kind) {
        return switch (kind) {
            case POSTGRESQL -> normalizedSchema.equals("pg_catalog")
                    || normalizedSchema.equals("information_schema")
                    || normalizedSchema.startsWith("pg_");
            case MYSQL -> MYSQL_SYSTEM_SCHEMAS.contains(normalizedSchema);
            case MARIADB -> throw new UnsupportedOperationException("MariaDB support pending");
        };
    }

    private static void validateTableFunction(TableFunction tf, DatabaseKind kind, Set<String> ctes) {
        if (tf.getPivot() != null || tf.getUnPivot() != null || tf.getSampleClause() != null) {
            throw forbiddenNode();
        }
        boolean foundAny = false;
        if (tf.getFunction() != null) {
            foundAny = true;
            validateFunction(tf.getFunction(), kind, ctes);
        }
        if (tf.getFunctions() != null && !tf.getFunctions().isEmpty()) {
            foundAny = true;
            for (Function fn : tf.getFunctions()) {
                validateFunction(fn, kind, ctes);
            }
        }
        if (tf.getRowsFromFunctions() != null && !tf.getRowsFromFunctions().isEmpty()) {
            foundAny = true;
            for (Function fn : tf.getRowsFromFunctions()) {
                validateFunction(fn, kind, ctes);
            }
        }
        if (!foundAny) {
            throw forbiddenNode();
        }
    }

    private static void validateJoin(Join join, DatabaseKind kind, Set<String> ctes) {
        if (join.getJoinHint() != null
                || join.getJoinWindow() != null
                || join.isApply()
                || join.isAsOf()
                || join.isGlobal()
                || join.isWindowJoin()
                || join.isArray()
                || join.isSemi()
                || join.isStraight()) {
            throw forbiddenNode();
        }
        if (join.getFromItem() != null) {
            validateFromItem(join.getFromItem(), kind, ctes);
        }
        if (join.getOnExpressions() != null) {
            for (Expression on : join.getOnExpressions()) {
                validateExpression(on, kind, ctes);
            }
        }
        if (join.getUsingColumns() != null) {
            for (Column col : join.getUsingColumns()) {
                validateExpression(col, kind, ctes);
            }
        }
    }

    private static void validateGroupBy(GroupByElement groupBy, DatabaseKind kind, Set<String> ctes) {
        if (groupBy == null) {
            return;
        }
        validateExpressionList(groupBy.getGroupByExpressionList(), kind, ctes);
        if (groupBy.getGroupingSets() != null) {
            for (ExpressionList<Expression> set : groupBy.getGroupingSets()) {
                validateExpressionList(set, kind, ctes);
            }
        }
    }

    private static void validateOrderBy(List<OrderByElement> orderBy, DatabaseKind kind, Set<String> ctes) {
        if (orderBy == null) {
            return;
        }
        for (OrderByElement elem : orderBy) {
            if (elem.getWithFill() != null) {
                throw forbiddenNode();
            }
            if (elem.getExpression() != null) {
                validateExpression(elem.getExpression(), kind, ctes);
            }
        }
    }

    private static void validateLimit(Limit limit, DatabaseKind kind, Set<String> ctes) {
        if (limit == null) {
            return;
        }
        if (limit.getRowCount() != null) {
            validateExpression(limit.getRowCount(), kind, ctes);
        }
        if (limit.getOffset() != null) {
            validateExpression(limit.getOffset(), kind, ctes);
        }
        validateExpressionList(limit.getByExpressions(), kind, ctes);
    }

    private static void validateOffset(Offset offset, DatabaseKind kind, Set<String> ctes) {
        if (offset != null && offset.getOffset() != null) {
            validateExpression(offset.getOffset(), kind, ctes);
        }
    }

    private static void validateFetch(Fetch fetch, DatabaseKind kind, Set<String> ctes) {
        if (fetch == null) {
            return;
        }
        if (fetch.getExpression() != null) {
            validateExpression(fetch.getExpression(), kind, ctes);
        }
    }

    private static void validateWindowDefinition(WindowDefinition wd, DatabaseKind kind, Set<String> ctes) {
        if (wd == null) {
            return;
        }
        validateExpressionList(wd.getPartitionExpressionList(), kind, ctes);
        validateOrderBy(wd.getOrderByElements(), kind, ctes);
        validateWindowElement(wd.getWindowElement(), kind, ctes);
    }

    private static void validateWindowElement(WindowElement we, DatabaseKind kind, Set<String> ctes) {
        if (we == null) {
            return;
        }
        validateWindowOffset(we.getOffset(), kind, ctes);
        WindowRange range = we.getRange();
        if (range != null) {
            validateWindowOffset(range.getStart(), kind, ctes);
            validateWindowOffset(range.getEnd(), kind, ctes);
        }
    }

    private static void validateWindowOffset(WindowOffset wo, DatabaseKind kind, Set<String> ctes) {
        if (wo != null && wo.getExpression() != null) {
            validateExpression(wo.getExpression(), kind, ctes);
        }
    }

    private static void validateExpression(Expression expr, DatabaseKind kind, Set<String> ctes) {
        if (expr == null) {
            return;
        }
        // Fail-closed exact class whitelist check
        if (!ALLOWED_EXPRESSION_TYPES.contains(expr.getClass())) {
            throw forbiddenNode();
        }

        if (expr instanceof Column col) {
            if (col.getArrayConstructor() != null
                    || col.getOldOracleJoinSyntax() != 0
                    || col.getReturningReferenceType() != null) {
                throw forbiddenNode();
            }
            checkNiladicSessionFunction(col, kind);
        } else if (expr instanceof AllTableColumns allTableCols) {
            // Subclass must precede AllColumns; check both subclass and inherited fields.
            if (allTableCols.getReturningReferenceType() != null
                    || allTableCols.getExceptColumns() != null
                    || allTableCols.getReplaceExpressions() != null
                    || allTableCols.getExceptKeyword() != null) {
                throw forbiddenNode();
            }
        } else if (expr instanceof AllColumns allCols) {
            if (allCols.getExceptColumns() != null
                    || allCols.getReplaceExpressions() != null
                    || allCols.getExceptKeyword() != null) {
                throw forbiddenNode();
            }
        } else if (expr instanceof LongValue
                || expr instanceof DoubleValue
                || expr instanceof StringValue
                || expr instanceof NullValue
                || expr instanceof BooleanValue
                || expr instanceof DateValue
                || expr instanceof TimeValue
                || expr instanceof TimestampValue
                || expr instanceof DateTimeLiteralExpression
                || expr instanceof DateUnitExpression) {
            // Safe leaf literal / unit node
        } else if (expr instanceof TimeKeyExpression timeKey) {
            String key = timeKey.getStringValue();
            if (key == null) {
                throw forbiddenNode();
            }
            String normalized = key.trim().toLowerCase(Locale.ROOT);
            if (normalized.endsWith("()")) {
                normalized = normalized.substring(0, normalized.length() - 2);
            }
            if (!ALLOWED_TIME_KEYS.contains(normalized)) {
                throw forbiddenNode();
            }
        } else if (expr instanceof SignedExpression signed) {
            if (signed.getSign() != '+' && signed.getSign() != '-') {
                throw forbiddenNode();
            }
            validateExpression(signed.getExpression(), kind, ctes);
        } else if (expr instanceof NotExpression notExpr) {
            if (notExpr.isExclamationMark()) {
                throw forbiddenNode();
            }
            validateExpression(notExpr.getExpression(), kind, ctes);
        } else if (expr instanceof Concat concat) {
            if (kind == DatabaseKind.MYSQL) {
                throw forbiddenNode();
            }
            validateBinary(concat, kind, ctes);
        } else if (expr instanceof LikeExpression like) {
            if (like.getOldOracleJoinSyntax() != 0 || like.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateLikeKeyword(like.getLikeKeyWord(), kind);
            validateBinary(like, kind, ctes);
            if (like.getEscape() != null) {
                validateExpression(like.getEscape(), kind, ctes);
            }
        } else if (expr instanceof IsDistinctExpression distinctExpr) {
            if (distinctExpr.getOldOracleJoinSyntax() != 0 || distinctExpr.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateBinary(distinctExpr, kind, ctes);
        } else if (expr instanceof ComparisonOperator cmp) {
            if (cmp.getOldOracleJoinSyntax() != 0 || cmp.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateBinary(cmp, kind, ctes);
        } else if (expr instanceof BinaryExpression bin) {
            // Addition, Subtraction, Multiplication, Division, Modulo, AndExpression, OrExpression
            validateBinary(bin, kind, ctes);
        } else if (expr instanceof InExpression inExpr) {
            if (inExpr.getOldOracleJoinSyntax() != 0 || inExpr.getOraclePriorPosition() != 0 || inExpr.isGlobal()) {
                throw forbiddenNode();
            }
            validateExpression(inExpr.getLeftExpression(), kind, ctes);
            validateExpression(inExpr.getRightExpression(), kind, ctes);
        } else if (expr instanceof ExpressionList<?> list) {
            // Covers ExpressionList, ParenthesedExpressionList, NamedExpressionList
            for (Object item : list) {
                if (item instanceof Expression child) {
                    validateExpression(child, kind, ctes);
                } else if (item != null) {
                    throw forbiddenNode();
                }
            }
        } else if (expr instanceof Between between) {
            if (between.getOldOracleJoinSyntax() != 0 || between.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateExpression(between.getLeftExpression(), kind, ctes);
            validateExpression(between.getBetweenExpressionStart(), kind, ctes);
            validateExpression(between.getBetweenExpressionEnd(), kind, ctes);
        } else if (expr instanceof IsNullExpression isNull) {
            if (isNull.getOldOracleJoinSyntax() != 0 || isNull.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateExpression(isNull.getLeftExpression(), kind, ctes);
        } else if (expr instanceof IsBooleanExpression isBool) {
            if (isBool.getOldOracleJoinSyntax() != 0 || isBool.getOraclePriorPosition() != 0) {
                throw forbiddenNode();
            }
            validateExpression(isBool.getLeftExpression(), kind, ctes);
        } else if (expr instanceof ExistsExpression exists) {
            validateExpression(exists.getRightExpression(), kind, ctes);
        } else if (expr instanceof AnyComparisonExpression any) {
            if (any.getSelect() == null) {
                throw forbiddenNode();
            }
            validateSelect(any.getSelect(), kind, ctes);
        } else if (expr instanceof CaseExpression caseExpr) {
            validateExpression(caseExpr.getSwitchExpression(), kind, ctes);
            if (caseExpr.getWhenClauses() != null) {
                for (WhenClause wc : caseExpr.getWhenClauses()) {
                    validateExpression(wc, kind, ctes);
                }
            }
            validateExpression(caseExpr.getElseExpression(), kind, ctes);
        } else if (expr instanceof WhenClause wc) {
            validateExpression(wc.getWhenExpression(), kind, ctes);
            validateExpression(wc.getThenExpression(), kind, ctes);
        } else if (expr instanceof CastExpression cast) {
            if ((cast.getColumnDefinitions() != null && !cast.getColumnDefinitions().isEmpty())
                    || cast.getFormat() != null) {
                throw forbiddenNode();
            }
            if (cast.keyword != null) {
                if (!"CAST".equalsIgnoreCase(cast.keyword)) {
                    throw forbiddenNode();
                }
            } else if (kind == DatabaseKind.MYSQL) {
                throw forbiddenNode();
            }
            validateColDataType(cast.getColDataType());
            validateExpression(cast.getLeftExpression(), kind, ctes);
        } else if (expr instanceof ExtractExpression extract) {
            validateExpression(extract.getExpression(), kind, ctes);
        } else if (expr instanceof IntervalExpression interval) {
            validateExpression(interval.getExpression(), kind, ctes);
        } else if (expr instanceof TimezoneExpression tz) {
            validateExpression(tz.getLeftExpression(), kind, ctes);
            if (tz.getTimezoneExpressions() != null) {
                for (Expression tzExpr : tz.getTimezoneExpressions()) {
                    validateExpression(tzExpr, kind, ctes);
                }
            }
        } else if (expr instanceof TrimFunction trim) {
            validateExpression(trim.getExpression(), kind, ctes);
            validateExpression(trim.getFromExpression(), kind, ctes);
        } else if (expr instanceof Function fn) {
            validateFunction(fn, kind, ctes);
        } else if (expr instanceof AnalyticExpression ae) {
            validateAnalyticExpression(ae, kind, ctes);
        } else if (expr instanceof Select subSelect) {
            // ParenthesedSelect, PlainSelect, SetOperationList
            validateSelect(subSelect, kind, ctes);
        } else {
            throw forbiddenNode();
        }
    }

    private static void validateBinary(BinaryExpression bin, DatabaseKind kind, Set<String> ctes) {
        validateExpression(bin.getLeftExpression(), kind, ctes);
        validateExpression(bin.getRightExpression(), kind, ctes);
    }

    private static void validateFunction(Function fn, DatabaseKind kind, Set<String> ctes) {
        if (fn.isEscaped()
                || fn.getKeep() != null
                || fn.getAttribute() != null
                || fn.getAttributeColumn() != null
                || fn.getOnOverflowTruncate() != null
                || (fn.getChainedParameters() != null && !fn.getChainedParameters().isEmpty())
                || fn.getHavingClause() != null
                || fn.getLimit() != null
                || fn.getExtraKeyword() != null) {
            throw forbiddenNode();
        }
        String normalizedName = FunctionWhitelist.check(fn.getMultipartName(), kind);

        validateExpressionList(fn.getParameters(), kind, ctes);
        validateExpressionList(fn.getNamedParameters(), kind, ctes);
        validateOrderBy(fn.getOrderByElements(), kind, ctes);
        if (fn.getKeywordArguments() != null && !fn.getKeywordArguments().isEmpty()) {
            // Only MySQL group_concat(... SEPARATOR '<literal>') is permitted to carry KeywordArguments.
            // Other forms (e.g. BINARY sleep(5), VARIADIC pg_sleep(5)) are parsed as KeywordArgument(keyword=<fn>)
            // and would bypass FunctionWhitelist if allowed.
            if (kind != DatabaseKind.MYSQL
                    || !"group_concat".equals(normalizedName)
                    || fn.getKeywordArguments().size() != 1) {
                throw forbiddenNode();
            }
            Function.KeywordArgument kwArg = fn.getKeywordArguments().get(0);
            if (!"SEPARATOR".equalsIgnoreCase(kwArg.getKeyword())
                    || !(kwArg.getExpression() instanceof StringValue)) {
                throw forbiddenNode();
            }
            validateExpression(kwArg.getExpression(), kind, ctes);
        }
    }

    private static void validateAnalyticExpression(AnalyticExpression ae, DatabaseKind kind, Set<String> ctes) {
        if (ae.getKeep() != null
                || ae.getOnOverflowTruncate() != null
                || ae.getHavingClause() != null
                || ae.getLimit() != null
                || (ae.getKeywordArguments() != null && !ae.getKeywordArguments().isEmpty())) {
            throw forbiddenNode();
        }
        FunctionWhitelist.check(FunctionWhitelist.splitQualifiedName(ae.getName()), kind);

        validateExpression(ae.getExpression(), kind, ctes);
        validateExpression(ae.getOffset(), kind, ctes);
        validateExpression(ae.getDefaultValue(), kind, ctes);
        validateExpression(ae.getFilterExpression(), kind, ctes);
        validateExpressionList(ae.getPartitionExpressionList(), kind, ctes);
        validateOrderBy(ae.getOrderByElements(), kind, ctes);
        validateOrderBy(ae.getFuncOrderBy(), kind, ctes);
        validateWindowElement(ae.getWindowElement(), kind, ctes);
        validateWindowDefinition(ae.getWindowDefinition(), kind, ctes);
    }

    private static void validateLikeKeyword(LikeExpression.KeyWord keyword, DatabaseKind kind) {
        if (keyword == null || keyword == LikeExpression.KeyWord.LIKE) {
            return;
        }
        if (kind == DatabaseKind.POSTGRESQL && keyword == LikeExpression.KeyWord.ILIKE) {
            return;
        }
        throw forbiddenNode();
    }

    private static void validateColDataType(ColDataType dataType) {
        if (dataType == null) {
            return;
        }
        if (dataType.getArgumentsStringList() != null) {
            for (String arg : dataType.getArgumentsStringList()) {
                if (arg == null || !DIGITS_ONLY.matcher(arg.trim()).matches()) {
                    throw forbiddenNode();
                }
            }
        }
        String rawType = dataType.getDataType();
        if (rawType != null && rawType.indexOf('(') >= 0) {
            // Any parenthesized type modifier (e.g. VARCHAR (20), DECIMAL (10, 2), TIMESTAMP(6))
            // may contain only integer digits, commas, and ASCII whitespace.
            int depth = 0;
            for (int i = 0; i < rawType.length(); i++) {
                char c = rawType.charAt(i);
                if (c == '(') {
                    depth++;
                    if (depth > 1) {
                        throw forbiddenNode();
                    }
                } else if (c == ')') {
                    depth--;
                    if (depth < 0) {
                        throw forbiddenNode();
                    }
                } else if (depth > 0 && !(c >= '0' && c <= '9') && c != ',' && c != ' ') {
                    throw forbiddenNode();
                }
            }
            if (depth != 0) {
                throw forbiddenNode();
            }
        }
    }

    private static void checkNiladicSessionFunction(Column col, DatabaseKind kind) {
        if (col.getTable() != null) {
            return;
        }
        String raw = col.getColumnName();
        if (raw == null || raw.isEmpty()) {
            return;
        }
        // Quoted identifiers (e.g. "current_user" / `current_user`) refer to columns, not niladic functions.
        char first = raw.charAt(0);
        if (first == '"' || first == '`') {
            return;
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (FORBIDDEN_NILADIC_FUNCTIONS.contains(lower)
                || (kind == DatabaseKind.POSTGRESQL && "user".equals(lower))) {
            throw FunctionWhitelist.functionNotAllowed(lower);
        }
    }

    private static void validateExpressionList(ExpressionList<?> list, DatabaseKind kind, Set<String> ctes) {
        if (list == null) {
            return;
        }
        for (Object item : list) {
            if (item instanceof Expression child) {
                validateExpression(child, kind, ctes);
            } else if (item != null) {
                throw forbiddenNode();
            }
        }
    }

    private static String normalizeCteName(String rawName, DatabaseKind kind) {
        if (rawName == null) {
            return "";
        }
        if (kind == DatabaseKind.POSTGRESQL) {
            if (rawName.length() >= 2 && rawName.charAt(0) == '"' && rawName.charAt(rawName.length() - 1) == '"') {
                return FunctionWhitelist.unquote(rawName);
            }
            return rawName.toLowerCase(Locale.ROOT);
        }
        return FunctionWhitelist.unquote(rawName).toLowerCase(Locale.ROOT);
    }

    private static ApiException notSelect() {
        return new ApiException(
                ErrorCode.SQL_NOT_ALLOWED,
                "只允许只读 SELECT 语句",
                SqlNotAllowedDetails.of(SqlNotAllowedReason.NOT_SELECT));
    }

    private static ApiException forbiddenClause() {
        return new ApiException(
                ErrorCode.SQL_NOT_ALLOWED,
                "不允许使用写入或加锁子句",
                SqlNotAllowedDetails.of(SqlNotAllowedReason.FORBIDDEN_CLAUSE));
    }

    private static ApiException forbiddenNode() {
        return new ApiException(
                ErrorCode.SQL_NOT_ALLOWED,
                "不支持的 SQL 语法结构",
                SqlNotAllowedDetails.of(SqlNotAllowedReason.FORBIDDEN_NODE));
    }
}
