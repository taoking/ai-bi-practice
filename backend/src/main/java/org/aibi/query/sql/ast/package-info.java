/**
 * The SQL AST of the small builder (ADR-003): immutable nodes for one SELECT. Identifiers come from metadata and
 * are quoted by the dialect when rendered; user values only travel in {@link org.aibi.query.sql.ast.Param}.
 * Built from the IR by {@code org.aibi.query.plan.IrToAst}, turned into SQL text by
 * {@code org.aibi.query.sql.render.SqlRenderer}.
 */
package org.aibi.query.sql.ast;
