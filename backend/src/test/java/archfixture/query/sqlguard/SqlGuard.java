package archfixture.query.sqlguard;

/** Allowed: SqlGuard creates ValidatedSql. */
public class SqlGuard {
    ValidatedSql validate() {
        return new ValidatedSql();
    }
}
