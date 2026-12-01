package org.aibi.common.reference;

/** What is about to be deleted and may be referenced (架构 §2.3 "删除时的引用检查", 数据模型 §6). */
public enum ReferencedType {
    USER,
    DATASOURCE,
    DATASET,
    DATASET_FIELD,
    CHART
}
