package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单条记忆记录：携带租户、可选会话、业务域、层级/类型、密级、内容、来源、置信度、状态与过期时间；
 * 四层记忆共用统一记录结构，通过 layer 与 type 定位。
 */
public record MemoryRecord(
        String memoryId,
        String tenantId,
        String sessionId,
        String domain,
        MemoryLayer layer,
        MemoryType type,
        MemoryClassification classification,
        String content,
        String source,
        String sourceSessionId,
        double confidence,
        MemoryStatus status,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt,
        Map<String, Object> metadata) {

    public MemoryRecord {
        memoryId = memoryId == null ? "" : memoryId.trim();
        tenantId = tenantId == null ? "" : tenantId.trim();
        sessionId = blankToNull(sessionId);
        domain = domain == null ? "" : domain.trim();
        if (type == null && layer == null) {
            layer = MemoryLayer.L2;
            type = MemoryType.FACT;
        } else if (type == null) {
            type = MemoryType.defaultFor(layer);
        } else if (layer == null) {
            layer = type.layer();
        }
        if (type.layer() != layer) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "记忆类型与层级不匹配: " + layer + "/" + type,
                    Map.<String, Object>of("layer", layer.name(), "type", type.name()));
        }
        classification = classification == null ? MemoryClassification.INTERNAL : classification;
        content = content == null ? "" : content;
        source = source == null ? "" : source;
        sourceSessionId = blankToNull(sourceSessionId);
        confidence = Double.isNaN(confidence) ? 0d : Math.max(0d, Math.min(1d, confidence));
        status = status == null ? MemoryStatus.ACTIVE : status;
        createdAt = createdAt == null ? Instant.now() : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
        metadata = immutableMetadata(metadata);
    }

    public boolean active() {
        return status == MemoryStatus.ACTIVE;
    }

    public boolean expiredAt(Instant now) {
        return expiresAt != null && now != null && !now.isBefore(expiresAt);
    }

    public MemoryRecord withStatus(MemoryStatus newStatus, Instant at) {
        Instant effectiveAt = at == null ? Instant.now() : at;
        return new MemoryRecord(memoryId, tenantId, sessionId, domain, layer, type, classification,
                content, source, sourceSessionId, confidence, newStatus, createdAt, effectiveAt, expiresAt,
                metadata);
    }

    public MemoryRecord withMetadata(Map<String, Object> newMetadata) {
        return new MemoryRecord(memoryId, tenantId, sessionId, domain, layer, type, classification,
                content, source, sourceSessionId, confidence, status, createdAt, updatedAt, expiresAt,
                newMetadata);
    }

    public static Builder builder() {
        return new Builder();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Map<String, Object> immutableMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key != null && value != null) {
                copy.put(key, value);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    public static final class Builder {
        private String memoryId;
        private String tenantId;
        private String sessionId;
        private String domain;
        private MemoryLayer layer;
        private MemoryType type;
        private MemoryClassification classification = MemoryClassification.INTERNAL;
        private String content;
        private String source;
        private String sourceSessionId;
        private double confidence = 0.8d;
        private MemoryStatus status = MemoryStatus.ACTIVE;
        private Instant createdAt;
        private Instant updatedAt;
        private Instant expiresAt;
        private Map<String, Object> metadata = Map.of();

        public Builder memoryId(String v) { this.memoryId = v; return this; }
        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder domain(String v) { this.domain = v; return this; }
        public Builder layer(MemoryLayer v) { this.layer = v; return this; }
        public Builder type(MemoryType v) { this.type = v; return this; }
        public Builder classification(MemoryClassification v) { this.classification = v; return this; }
        public Builder content(String v) { this.content = v; return this; }
        public Builder source(String v) { this.source = v; return this; }
        public Builder sourceSessionId(String v) { this.sourceSessionId = v; return this; }
        public Builder confidence(double v) { this.confidence = v; return this; }
        public Builder status(MemoryStatus v) { this.status = v; return this; }
        public Builder createdAt(Instant v) { this.createdAt = v; return this; }
        public Builder updatedAt(Instant v) { this.updatedAt = v; return this; }
        public Builder expiresAt(Instant v) { this.expiresAt = v; return this; }
        public Builder metadata(Map<String, Object> v) { this.metadata = v; return this; }

        public MemoryRecord build() {
            return new MemoryRecord(memoryId, tenantId, sessionId, domain, layer, type, classification,
                    content, source, sourceSessionId, confidence, status, createdAt, updatedAt, expiresAt,
                    metadata);
        }
    }
}
