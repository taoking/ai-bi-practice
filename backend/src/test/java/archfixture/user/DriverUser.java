package archfixture.user;

import java.sql.DriverManager;
import java.sql.SQLException;

/** Violates rule 8: raw DriverManager outside datasource and query. */
public class DriverUser {
    void connect() throws SQLException {
        DriverManager.getConnection("jdbc:postgresql://x/y");
    }
}
