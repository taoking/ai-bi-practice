package archfixture.query.plan;

import java.util.function.Supplier;

import archfixture.query.sqlguard.ValidatedSql;

/** Violates rule 3 through a constructor reference. */
public class SqlSmugglerByReference {
    Supplier<ValidatedSql> factory = ValidatedSql::new;
}
