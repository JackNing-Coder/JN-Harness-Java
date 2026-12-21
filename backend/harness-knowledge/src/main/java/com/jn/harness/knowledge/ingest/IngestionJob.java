package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.Classification;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 知识入库任务记录：记录来源、租户、密级、对象存储位置、处理状态、失败原因与索引计数。 */
public record IngestionJob(
        String jobId,
        String tenantId,
        String documentId,
        String source,
        String contentType,
        Classification classification,
        boolean extractGraph,
        String objectKey,
        String objectLocation,
        IngestionStatus status,
        String failureReason,
        int attempts,
        int chunkCount,
        int vectorCount,
        int graphNodeCount,
        int graphEdgeCount,
        Map<String, Object> metadata,
        Instant createdAt,
        Instant updatedAt) {

    public IngestionJob {
        classification = classification == null ? Classification.INTERNAL : classification;
        status = status == null ? IngestionStatus.PENDING : status;
        metadata = immutable(metadata);
    }

    public IngestionJob withRunning(String location, int attempt, Instant now) {
        return new IngestionJob(jobId, tenantId, documentId, source, contentType, classification,
                extractGraph, objectKey, location, IngestionStatus.RUNNING, null, attempt,
                0, 0, 0, 0, metadata, createdAt, now);
    }

    public IngestionJob withCompleted(String location, int attempt, int chunks, int vectors,
                                      int graphNodes, int graphEdges, Instant now) {
        return new IngestionJob(jobId, tenantId, documentId, source, contentType, classification,
                extractGraph, objectKey, location, IngestionStatus.COMPLETED, null, attempt,
                chunks, vectors, graphNodes, graphEdges, metadata, createdAt, now);
    }

    public IngestionJob withFailed(String location, int attempt, String reason, Instant now) {
        return new IngestionJob(jobId, tenantId, documentId, source, contentType, classification,
                extractGraph, objectKey, location, IngestionStatus.FAILED, reason, attempt,
                0, 0, 0, 0, metadata, createdAt, now);
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
