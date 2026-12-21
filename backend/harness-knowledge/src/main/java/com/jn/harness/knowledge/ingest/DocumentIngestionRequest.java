package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.Classification;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 文档入库请求：租户、文档标识、来源、密级、原文与可选图谱抽取标记。 */
public record DocumentIngestionRequest(
        String tenantId,
        String documentId,
        String source,
        String contentType,
        Classification classification,
        String content,
        Map<String, Object> metadata,
        boolean extractGraph) {

    public DocumentIngestionRequest {
        classification = classification == null ? Classification.INTERNAL : classification;
        metadata = immutable(metadata);
    }

    public static DocumentIngestionRequest of(String tenantId, String source, String content) {
        return new DocumentIngestionRequest(tenantId, null, source, "text/plain;charset=UTF-8",
                Classification.INTERNAL, content, Map.of(), false);
    }

    public DocumentIngestionRequest withDocumentId(String documentId) {
        return new DocumentIngestionRequest(tenantId, documentId, source, contentType, classification,
                content, metadata, extractGraph);
    }

    public DocumentIngestionRequest withContentType(String contentType) {
        return new DocumentIngestionRequest(tenantId, documentId, source, contentType, classification,
                content, metadata, extractGraph);
    }

    public DocumentIngestionRequest withClassification(Classification classification) {
        return new DocumentIngestionRequest(tenantId, documentId, source, contentType, classification,
                content, metadata, extractGraph);
    }

    public DocumentIngestionRequest withMetadata(Map<String, Object> metadata) {
        return new DocumentIngestionRequest(tenantId, documentId, source, contentType, classification,
                content, metadata, extractGraph);
    }

    public DocumentIngestionRequest withExtractGraph(boolean extractGraph) {
        return new DocumentIngestionRequest(tenantId, documentId, source, contentType, classification,
                content, metadata, extractGraph);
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
