/**
 * Reference checks before deleting (架构 §2.2 {@code common.reference}, §2.3; 数据模型 §6; PRD US-72): referring
 * modules implement {@link org.aibi.common.reference.ReferenceProvider}, deleting modules ask
 * {@link org.aibi.common.reference.ReferenceRegistry}.
 */
package org.aibi.common.reference;
