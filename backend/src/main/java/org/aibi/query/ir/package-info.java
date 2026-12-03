/**
 * The query IR (ADR-002 rule 4). Internal to the query module: other modules cannot depend on it
 * (架构 §2.4 rule 1), so it can change without touching them. Built from the chart spec by {@code SpecToIr}
 * (Sprint 3) or directly by each endpoint's request type.
 */
package org.aibi.query.ir;
