/**
 * Interfaces the query module needs and other modules implement (架构 §2.2, §2.3): {@link
 * org.aibi.query.spi.DatasetLookup} is implemented by the dataset module, so query never depends on it. The enums
 * here are contract values the lookup carries.
 */
package org.aibi.query.spi;
