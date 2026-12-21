package com.jn.harness.memory.model;

import java.util.LinkedHashMap;
import java.util.Map;

/** 显式 memory_add 写入请求：租户、业务域、记忆类型、密级与内容为必填校验项。 */
public record MemoryWriteRequest(
        String tenantId,
        String sessionId,
        String domain,
        Object type,
        Object classification,
        String content,
        double confidence,
        String source,
        Map<String, Object> metadata) {

    public MemoryWriteRequest {
        metadata = metadata == null ? Map.of() : immutable(metadata);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static MemoryWriteRequest of(String tenantId, String domain, Object type, Object classification,
                                        String content) {
        return builder().tenantId(tenantId).domain(domain).type(type).classification(classification)
                .content(content).build();
    }

    private static Map<String, Object> immutable(Map<String, Object> metadata) {
        Map<String, Object> copy = new LinkedHashMap<>();
        metadata.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return java.util.Collections.unmodifiableMap(copy);
    }

    public static final class Builder {
        private String tenantId;
        private String sessionId;
        private String domain;
        private Object type = MemoryType.PREFERENCE;
        private Object classification = MemoryClassification.INTERNAL;
        private String content;
        private double confidence = 0.8d;
        private String source = "memory_add";
        private Map<String, Object> metadata = Map.of();

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder domain(String v) { this.domain = v; return this; }
        public Builder type(Object v) { this.type = v; return this; }
        public Builder classification(Object v) { this.classification = v; return this; }
        public Builder content(String v) { this.content = v; return this; }
        public Builder confidence(double v) { this.confidence = v; return this; }
        public Builder source(String v) { this.source = v; return this; }
        public Builder metadata(Map<String, Object> v) { this.metadata = v; return this; }

        public MemoryWriteRequest build() {
            return new MemoryWriteRequest(tenantId, sessionId, domain, type, classification, content,
                    confidence, source, metadata);
        }
    }
}
