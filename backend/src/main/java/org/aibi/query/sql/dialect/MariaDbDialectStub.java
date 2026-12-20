package org.aibi.query.sql.dialect;

import java.sql.SQLException;

import org.aibi.common.error.ErrorCode;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.TimeGrain;
import org.aibi.query.sql.ast.OrderItem;

/** Temporary until the MariaDB renderer lands in #330. */
enum MariaDbDialectStub implements Dialect {
    INSTANCE;

    @Override
    public DatabaseKind kind() {
        return DatabaseKind.MARIADB;
    }

    @Override
    public String quoteIdentifier(String identifier) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public String renderLimit(int rows) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public String renderTimeBucket(String expression, TimeGrain grain) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public String renderAsText(String expression, DataType dataType) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public char likeEscape() {
        return '!';
    }

    @Override
    public String renderNullsLast(String expression, OrderItem.Direction direction) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public String renderBoolean(boolean value) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public ErrorCode mapError(SQLException e) {
        throw new UnsupportedOperationException("MariaDB support pending");
    }

    @Override
    public DialectCapabilities capabilities() {
        throw new UnsupportedOperationException("MariaDB support pending");
    }
}
