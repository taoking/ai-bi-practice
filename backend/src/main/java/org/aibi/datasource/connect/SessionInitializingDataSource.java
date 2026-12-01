package org.aibi.datasource.connect;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.aibi.datasource.api.DatabaseKind;

/**
 * Wraps the driver's {@link DataSource} and runs the session setup of ADR-006 §2 rule 3 on every new
 * physical connection, while it is still in auto-commit mode, before anyone else sees it (架构 §2.7.1).
 *
 * <p>Why not Hikari's {@code connectionInitSql}: the pool runs with {@code autoCommit=false}, so the
 * statements could land in an open transaction and the first query's {@code ROLLBACK} would undo
 * {@code SET search_path}. In auto-commit mode each {@code SET} takes effect at once.
 *
 * <p>Pooled and temporary (connection test) connections both go through this class. Hikari must be
 * configured with {@code setDataSource(wrapper)} only, never with a JDBC URL or driver class, or it
 * would open connections around this wrapper.
 */
public final class SessionInitializingDataSource implements DataSource {

    /** Executed one by one, in this order (架构 §2.7.1). */
    static final List<String> POSTGRES_INIT = List.of(
            "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY",
            "SET standard_conforming_strings = on",
            "SET search_path = pg_catalog");

    private final DataSource delegate;

    public SessionInitializingDataSource(DataSource delegate, DatabaseKind kind) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        if (Objects.requireNonNull(kind, "kind") != DatabaseKind.POSTGRESQL) {
            throw new UnsupportedOperationException("MySQL datasources arrive with US-15 (Sprint 2)");
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = delegate.getConnection();
        try {
            initialize(connection);
            return connection;
        } catch (SQLException | RuntimeException e) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /** Credentials come from the wrapped data source only. */
    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("credentials are fixed by the datasource definition");
    }

    private void initialize(Connection connection) throws SQLException {
        if (!connection.getAutoCommit()) {
            connection.setAutoCommit(true);
        }
        try (Statement statement = connection.createStatement()) {
            for (String sql : POSTGRES_INIT) {
                statement.execute(sql);
            }
        }
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return delegate.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        delegate.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        delegate.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return delegate.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return delegate.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        return delegate.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
        return iface.isInstance(this) || delegate.isWrapperFor(iface);
    }
}
