package archfixture.query.plan;

import archfixture.query.sqlguard.ValidatedSql;

/** Violates rule 3: constructs ValidatedSql outside sqlguard. */
public class SqlSmuggler {
    ValidatedSql smuggle() {
        return new ValidatedSql();
    }
}
