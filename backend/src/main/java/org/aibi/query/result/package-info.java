/**
 * Public part of the query module (架构 §2.2): the result every data endpoint returns, plus the contract enums
 * ({@code Aggregation}, {@code TimeGrain}) the result shares with the IR. The enums live here and not in
 * {@code query.spec} because SQL generation needs them and must not see the spec (架构 §2.4 rule 4).
 * {@code DataType} is used by other modules too and lives in {@code common.type}.
 */
package org.aibi.query.result;
