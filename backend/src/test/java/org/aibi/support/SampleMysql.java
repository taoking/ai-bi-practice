package org.aibi.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The sample MySQL of PRD US-18 for datasource tests (US-15), started once per test JVM and shared by all test
 * classes. Built as {@code sample-data/README.md} "后端集成测试复用" describes; Testcontainers' reaper removes it.
 *
 * <p>Accounts: {@link #SUPERUSER} (root), {@link #READER} (bi_reader), {@link #WRITER} (bi_writer). Tests that
 * create extra accounts or objects must use unique names and drop them again.
 *
 * <p>{@link #withoutTimeZones()} is a second, empty mysql:8.4.13 started with {@code MYSQL_INITDB_SKIP_TZINFO}, so it
 * has no time zone tables (架构 §2.8.3); it only has the database {@code sample} and a SELECT-only {@link #READER}.
 */
public final class SampleMysql {

    public static final String SUPERUSER = "root";
    public static final String SUPERUSER_PASSWORD = "root-pw";
    public static final String READER = "bi_reader";
    public static final String READER_PASSWORD = "reader-pw";
    public static final String WRITER = "bi_writer";
    public static final String WRITER_PASSWORD = "writer-pw";
    public static final String DATABASE = "sample";
    static final String IMAGE = "mysql:8.4.13";

    private static MySQLContainer container;
    private static MySQLContainer withoutTimeZones;

    private SampleMysql() {
    }

    public static synchronized MySQLContainer container() {
        if (container == null) {
            MySQLContainer mysql = new MySQLContainer(IMAGE)
                    .withUsername(SUPERUSER)
                    .withPassword(SUPERUSER_PASSWORD)
                    .withDatabaseName(DATABASE)
                    .withEnv("SAMPLE_MYSQL_READER_PASSWORD", READER_PASSWORD)
                    .withEnv("SAMPLE_MYSQL_WRITER_PASSWORD", WRITER_PASSWORD)
                    .withCopyFileToContainer(MountableFile.forHostPath(SamplePg.SAMPLE.resolve("mysql")),
                            "/docker-entrypoint-initdb.d/");
            mysql.start();
            container = mysql;
        }
        return container;
    }

    public static synchronized MySQLContainer withoutTimeZones() {
        if (withoutTimeZones == null) {
            MySQLContainer mysql = new MySQLContainer(IMAGE)
                    .withUsername(SUPERUSER)
                    .withPassword(SUPERUSER_PASSWORD)
                    .withDatabaseName(DATABASE)
                    .withEnv("MYSQL_INITDB_SKIP_TZINFO", "1")
                    .withCopyToContainer(Transferable.of("""
                            CREATE TABLE sample.t (id int);
                            CREATE USER 'bi_reader'@'%' IDENTIFIED BY 'reader-pw';
                            GRANT SELECT ON `sample`.* TO 'bi_reader'@'%';
                            """), "/docker-entrypoint-initdb.d/20-reader.sql");
            mysql.start();
            withoutTimeZones = mysql;
        }
        return withoutTimeZones;
    }

    public static String host() {
        return container().getHost();
    }

    public static int port() {
        return container().getMappedPort(MySQLContainer.MYSQL_PORT);
    }

    public static ConnectionSpec spec(String username, String password) {
        return spec(username, password, ZoneId.of("UTC"));
    }

    public static ConnectionSpec spec(String username, String password, ZoneId zone) {
        return new ConnectionSpec(DatabaseKind.MYSQL, host(), port(), DATABASE, username, password, zone);
    }

    /** {@link #READER} on the server without time zone tables. */
    public static ConnectionSpec specWithoutTimeZones(ZoneId zone) {
        MySQLContainer mysql = withoutTimeZones();
        return new ConnectionSpec(DatabaseKind.MYSQL, mysql.getHost(), mysql.getMappedPort(MySQLContainer.MYSQL_PORT),
                DATABASE, READER, READER_PASSWORD, zone);
    }

    /** A plain auto-commit connection without any of our guards, for setup and control experiments. */
    public static Connection raw(String username, String password) throws SQLException {
        return DriverManager.getConnection(container().getJdbcUrl(), username, password);
    }

    /** Runs statements as root, in auto-commit mode. */
    public static void asSuperuser(String... sql) throws SQLException {
        try (Connection connection = raw(SUPERUSER, SUPERUSER_PASSWORD); Statement statement = connection.createStatement()) {
            for (String s : sql) {
                statement.execute(s);
            }
        }
    }
}
