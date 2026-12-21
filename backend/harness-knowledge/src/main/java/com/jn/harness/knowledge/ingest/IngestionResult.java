package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.Classification;

import java.time.Instant;

/** 知识入库结果：返回任务状态、可检索标识（documentId）、对象位置与索引计数。 */
public record IngestionResult(
        String jobId,
        String tenantId,
        String documentId,
        String searchableId,
        String source,
        Classification classification,
        IngestionStatus status,
        String failureReason,
        int attempts,
        int chunkCount,
        int vectorCount,
        int graphNodeCount,
        int graphEdgeCount,
        String objectKey,
        String objectLocation,
        Instant createdAt,
        Instant updatedAt) {

    public static IngestionResult from(IngestionJob job) {
        return new IngestionResult(job.jobId(), job.tenantId(), job.documentId(), job.documentId(),
                job.source(), job.classification(), job.status(), job.failureReason(), job.attempts(),
                job.chunkCount(), job.vectorCount(), job.graphNodeCount(), job.graphEdgeCount(),
                job.objectKey(), job.objectLocation(), job.createdAt(), job.updatedAt());
    }
}
