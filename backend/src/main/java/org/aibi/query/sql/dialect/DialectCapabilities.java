package org.aibi.query.sql.dialect;

/**
 * Feature switches of a dialect (PRD US-22): what the database supports natively, for code that has to choose
 * a strategy outside the dialect's own rendering methods.
 *
 * @param nullsLastKeyword ORDER BY takes {@code NULLS LAST} (PG); otherwise nulls are put last with an extra
 *                         {@code expr IS NULL} key (MySQL, ADR-003 rule 6)
 * @param booleanType      the database has a real boolean type (PG); MySQL's {@code BOOLEAN} is
 *                         {@code TINYINT(1)} and comes back as a number
 */
public record DialectCapabilities(boolean nullsLastKeyword, boolean booleanType) {
}
