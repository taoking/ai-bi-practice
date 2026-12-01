/**
 * Bean Validation constraints shared by all modules for rules that {@code jakarta.validation.constraints} cannot
 * express, such as lengths counted in Unicode code points after stripping white space (PRD §2.8).
 * Hibernate Validator's own annotations are not allowed (ArchUnit rule 5).
 */
package org.aibi.common.validation;
