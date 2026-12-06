/**
 * Three-layer SQL safety guard for SQL datasets (ADR-006 §4, DS-16 / US-19):
 * <ol>
 *   <li>Lexical whitelist ({@code SqlLexer}) rejecting comments, backslashes, prefixes, {@code ?},
 *       PG {@code $}, escaped quoted identifiers, and unlisted tokens before parsing.</li>
 *   <li>JSqlParser 5.4 parsing with locked feature flags.</li>
 *   <li>AST statement/clause/node whitelist ({@code NodeWhitelist}) and function whitelist
 *       ({@code FunctionWhitelist}), producing {@link org.aibi.query.sqlguard.ValidatedSql}.</li>
 * </ol>
 *
 * <p>Only classes in this package may construct {@link org.aibi.query.sqlguard.ValidatedSql}
 * (enforced by both package-private visibility and {@code ArchitectureTest} rule 3).
 */
package org.aibi.query.sqlguard;
