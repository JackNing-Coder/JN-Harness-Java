package com.jn.harness.knowledge.ingest;

/** 知识入库任务状态：待处理、处理中、已完成、失败（可重试）。 */
public enum IngestionStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED
}
