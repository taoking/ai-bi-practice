package org.aibi.datasource.connect;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.AbstractDataSource;

/** ADR-006 T3. Only the driver's missing capability signal permits a single plaintext attempt. */
final class MariaDbTlsDataSource extends AbstractDataSource {
    private static final Pattern NO_SSL = Pattern.compile(
            "\\(conn=\\d+\\) Trying to connect with ssl, but ssl not enabled in the server");

    private final DataSource tls;
    private final DataSource plain;

    private final long budgetNanos;
    private final BooleanSupplier mayRetry;
    private final LongSupplier nanoTime;

    MariaDbTlsDataSource(DataSource tls, DataSource plain, Duration budget, BooleanSupplier mayRetry,
            LongSupplier nanoTime) {
        this.tls = tls;
        this.plain = plain;
        this.budgetNanos = budget.toNanos();
        this.mayRetry = mayRetry;
        this.nanoTime = nanoTime;
    }

    @Override
    public Connection getConnection() throws SQLException {
        // Pools reuse this wrapper. Each physical connection gets its own login window.
        long started = nanoTime.getAsLong();
        try {
            return tls.getConnection();
        } catch (SQLNonTransientConnectionException e) {
            // StandardClient.validateServerSslCapability in Connector/J 3.5.11. Server errors
            // have a wire error number, unlike this local driver error (-1).
            if (!"08000".equals(e.getSQLState()) || e.getErrorCode() != -1 || e.getCause() != null
                    || e.getMessage() == null || !NO_SSL.matcher(e.getMessage()).matches()) {
                throw e;
            }
            if (Thread.currentThread().isInterrupted() || nanoTime.getAsLong() - started >= budgetNanos
                    || !mayRetry.getAsBoolean()) {
                throw new SQLTimeoutException("MariaDB login expired or cancelled before TLS fallback", e);
            }
            return plain.getConnection();
        }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("credentials are fixed by the datasource definition");
    }
}
