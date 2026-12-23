package org.aibi.query.sql.dialect;

/**
 * Feature switches of a dialect (PRD US-22): what the database supports natively, for code that has to choose
 * a strategy outside the dialect's own rendering methods.
 *
 * @param nullsLastKeyword ORDER BY takes {@code NULLS LAST} (PG); otherwise nulls are put last with an extra
 *                         {@code expr IS NULL} key (MySQL, ADR-003 rule 6)
 * @param booleanType      the database has a real boolean type (PG); MySQL's {@code BOOLEAN} is
 *                         {@code TINYINT(1)} and comes back as a number
 * @param sortsTextPrefix  sorting may only look at the beginning of a text ({@code max_sort_length} of MySQL and MariaDB,
 *                         1024 bytes), so ranks and group order of long texts are not reliable (架构 §2.6.5); MySQL's
 *                         {@code 0900} collations sort the whole text, but the collation is not known here
 */
public record DialectCapabilities(boolean nullsLastKeyword, boolean booleanType, boolean sortsTextPrefix) {
}
