package org.aibi.datasource.connect;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.aibi.datasource.api.DatabaseKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    /**
     * MySQL 8.4's default {@code sql_mode} (checked on mysql:8.4.13), fixed so a server's own setting cannot change
     * how SQL is read: no {@code ANSI_QUOTES}, no {@code NO_BACKSLASH_ESCAPES} (ADR-006 §2 rule 3, §4 rule 3).
     */
    static final String MYSQL_SQL_MODE = "ONLY_FULL_GROUP_BY,STRICT_TRANS_TABLES,NO_ZERO_IN_DATE,NO_ZERO_DATE,"
            + "ERROR_FOR_DIVISION_BY_ZERO,NO_ENGINE_SUBSTITUTION";
    /** Decimal places {@code AVG} and {@code /} add (ADR-007 rule 1); a constant, not configurable. */
    static final int MYSQL_DIV_PRECISION_INCREMENT = 30;
    /** One statement (架构 §2.7.1, ADR-007 rule 1). */
    static final List<String> MYSQL_INIT = List.of(
            "SET SESSION transaction_read_only = ON, SESSION sql_mode = '" + MYSQL_SQL_MODE
                    + "', SESSION div_precision_increment = " + MYSQL_DIV_PRECISION_INCREMENT);

    /**
     * Texts computed without a text column (constants, {@code CASE}, {@code DATE_FORMAT}, {@code CAST(... AS CHAR)})
     * take the collation of the connection. This makes it the one that tables get by default, so that reports can link
     * the two (架构 §2.6.7). Setting it also sets {@code character_set_connection}: with a database that is not
     * {@code utf8mb4}, texts would lose characters, so nothing changes there.
     */
    static final String MYSQL_COLLATION = "SET SESSION collation_connection = "
            + "IF(@@character_set_database = 'utf8mb4', @@collation_database, @@collation_connection)";

    private static final Logger log = LoggerFactory.getLogger(SessionInitializingDataSource.class);

    private final DataSource delegate;
    private final DatabaseKind kind;
    private final List<String> init;
    private final BooleanSupplier allowed;

    public SessionInitializingDataSource(DataSource delegate, DatabaseKind kind) {
        this(delegate, kind, () -> true);
    }

    public SessionInitializingDataSource(DataSource delegate, DatabaseKind kind, BooleanSupplier allowed) {
        this.allowed = allowed;
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.init = switch (kind) {
            case POSTGRESQL -> POSTGRES_INIT;
            case MYSQL -> MYSQL_INIT;
            case MARIADB -> List.of("SET SESSION TRANSACTION READ ONLY",
                    "SET SESSION sql_mode = '" + MYSQL_SQL_MODE
                            + "', SESSION div_precision_increment = " + MYSQL_DIV_PRECISION_INCREMENT);
        };
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (!allowed.getAsBoolean()) {
            throw new SQLException("Datasource target unavailable", "08001");
        }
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

    /** Also used after a temporary MySQL connection passes the vendor probe. */
    public void initialize(Connection connection) throws SQLException {
        if (!connection.getAutoCommit()) {
            connection.setAutoCommit(true);
        }
        try (Statement statement = connection.createStatement()) {
            for (String sql : init) {
                statement.execute(sql);
            }
            if (kind.isMysqlFamily()) {
                useDatabaseCollation(statement);
            }
        }
    }

    /**
     * Unlike the statements before it, this one guards nothing: a server that refuses it stays usable, with the
     * collation it had. A lost connection (class 08) or an interrupted statement (class 70) is not a refusal; the
     * connection must not be used, or it would compare texts differently from the others of its pool.
     */
    private void useDatabaseCollation(Statement statement) throws SQLException {
        try {
            statement.execute(MYSQL_COLLATION);
        } catch (SQLException e) {
            String state = e.getSQLState();
            if (state == null || state.startsWith("08") || state.startsWith("70")) {
                throw e;
            }
            log.warn("datasource.collation_not_set type={} errorCode={} SQLSTATE={}", kind, e.getErrorCode(), state);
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
    public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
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
