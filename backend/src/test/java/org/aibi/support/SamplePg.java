package org.aibi.support;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The sample PostgreSQL of PRD US-18 for datasource tests, started once per test JVM and shared by all
 * test classes (importing 1.1 万行 takes seconds). Built exactly as {@code sample-data/README.md}
 * "后端集成测试复用（给 #33）" describes; Testcontainers' reaper removes it after the run.
 *
 * <p>Accounts: {@link #SUPERUSER} (postgres), {@link #READER} (bi_reader), {@link #WRITER} (bi_writer).
 * Tests that create extra roles or objects must use unique names and drop them again.
 */
public final class SamplePg {

    static final Path SAMPLE = Path.of("..", "sample-data").toAbsolutePath().normalize();

    public static final String SUPERUSER = "postgres";
    public static final String SUPERUSER_PASSWORD = "super-pw";
    public static final String READER = "bi_reader";
    public static final String READER_PASSWORD = "reader-pw";
    public static final String WRITER = "bi_writer";
    public static final String WRITER_PASSWORD = "writer-pw";
    public static final String DATABASE = "sample";

    private static PostgreSQLContainer container;

    private SamplePg() {
    }

    public static synchronized PostgreSQLContainer container() {
        if (container == null) {
            PostgreSQLContainer pg = new PostgreSQLContainer("postgres:18.7")
                    .withUsername("postgres")
                    .withPassword("super-pw")
                    .withDatabaseName("sample")
                    .withEnv("SAMPLE_PG_READER_PASSWORD", "reader-pw")
                    .withEnv("SAMPLE_PG_WRITER_PASSWORD", "writer-pw")
                    .withCopyFileToContainer(MountableFile.forHostPath(SAMPLE.resolve("pg")), "/docker-entrypoint-initdb.d/");
            pg.start();
            container = pg;
        }
        return container;
    }

    public static String host() {
        return container().getHost();
    }

    public static int port() {
        return container().getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT);
    }

    public static ConnectionSpec spec(String username, String password) {
        return new ConnectionSpec(DatabaseKind.POSTGRESQL, host(), port(), DATABASE, username, password, ZoneId.of("UTC"));
    }

    /** A plain auto-commit connection without any of our guards, for setup and control experiments. */
    public static Connection raw(String username, String password) throws SQLException {
        return DriverManager.getConnection(container().getJdbcUrl(), username, password);
    }

    /** Runs statements as the superuser, in auto-commit mode. */
    public static void asSuperuser(String... sql) throws SQLException {
        try (Connection connection = raw(SUPERUSER, SUPERUSER_PASSWORD); Statement statement = connection.createStatement()) {
            for (String s : sql) {
                statement.execute(s);
            }
        }
    }
}
