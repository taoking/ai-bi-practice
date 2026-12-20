package org.aibi.datasource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;

import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.connect.ConnectionSpec;
import org.aibi.datasource.connect.DriverDataSourceFactory;
import org.aibi.datasource.connect.SessionInitializingDataSource;
import org.testcontainers.mariadb.MariaDBContainer;
import org.testcontainers.utility.MountableFile;

public final class SampleMariaDb {
    public static final String IMAGE = "mariadb:11.4.14";
    public static final String PASSWORD = "reader@;?&=/#&permitRedirect=true";
    private static final MariaDBContainer DB = new MariaDBContainer(IMAGE)
            .withUsername("root").withPassword("root-pw").withDatabaseName("sample")
            .withEnv("MARIADB_ROOT_PASSWORD", "root-pw")
            .withEnv("SAMPLE_MARIADB_READER_PASSWORD", PASSWORD)
            .withEnv("SAMPLE_MARIADB_WRITER_PASSWORD", "writer-pw")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../sample-data/mariadb").toAbsolutePath()),
                    "/docker-entrypoint-initdb.d/");

    static {
        DB.start();
    }

    private SampleMariaDb() {
    }

    public static ConnectionSpec spec(String user, String password) {
        return new ConnectionSpec(DatabaseKind.MARIADB, DB.getHost(), DB.getMappedPort(3306),
                "sample", user, password, ZoneId.of("Asia/Shanghai"));
    }

    public static ConnectionSpec reader() {
        return spec("bi_reader", PASSWORD);
    }

    public static Connection open(ConnectionSpec spec) throws SQLException {
        var driver = new DriverDataSourceFactory().create(spec, Duration.ofSeconds(5), Duration.ofSeconds(10));
        return new SessionInitializingDataSource(driver, spec.kind()).getConnection();
    }

    public static Connection admin() throws SQLException {
        return DB.createConnection("");
    }
}
