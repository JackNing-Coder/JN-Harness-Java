package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/**
 * 记忆混合检索请求：查询词与租户标识必填，租户强隔离；密级上限默认 INTERNAL，
 * 仅召回不超过该密级且处于 ACTIVE 状态的目标层记忆；topK 限定 1 到 20。
 */
public final class MemorySearchRequest {

    public static final int DEFAULT_TOP_K = 5;
    public static final int MAX_TOP_K = 20;

    private final String tenantId;
    private final String query;
    private final MemoryClassification maxClassification;
    private final int topK;
    private final MemoryLayer layer;
    private final MemoryType type;
    private final String domain;

    private MemorySearchRequest(Builder builder) {
        this.tenantId = builder.tenantId == null ? "" : builder.tenantId.trim();
        this.query = builder.query == null ? "" : builder.query.trim();
        if (this.tenantId.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆检索缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (this.query.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆检索缺少查询词",
                    Map.<String, Object>of("field", "query"));
        }
        this.maxClassification = builder.maxClassification == null
                ? MemoryClassification.INTERNAL : builder.maxClassification;
        int requestedTopK = builder.topK <= 0 ? DEFAULT_TOP_K : builder.topK;
        this.topK = Math.min(requestedTopK, MAX_TOP_K);
        this.layer = builder.layer == null ? MemoryLayer.L2 : builder.layer;
        this.type = builder.type;
        if (this.type != null && this.type.layer() != this.layer) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "记忆检索类型与目标层级不匹配: " + this.layer + "/" + this.type,
                    Map.<String, Object>of("field", "type", "layer", this.layer.name()));
        }
        this.domain = builder.domain == null || builder.domain.isBlank() ? null : builder.domain.trim();
    }

    public static Builder builder() {
        return new Builder();
    }

    public String tenantId() { return tenantId; }
    public String query() { return query; }
    public MemoryClassification maxClassification() { return maxClassification; }
    public int topK() { return topK; }
    public MemoryLayer layer() { return layer; }
    public MemoryType type() { return type; }
    public String domain() { return domain; }

    public static final class Builder {
        private String tenantId;
        private String query;
        private MemoryClassification maxClassification = MemoryClassification.INTERNAL;
        private int topK = DEFAULT_TOP_K;
        private MemoryLayer layer = MemoryLayer.L2;
        private MemoryType type;
        private String domain;

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder query(String v) { this.query = v; return this; }
        public Builder maxClassification(MemoryClassification v) { this.maxClassification = v; return this; }
        public Builder topK(int v) { this.topK = v; return this; }
        public Builder layer(MemoryLayer v) { this.layer = v; return this; }
        public Builder type(MemoryType v) { this.type = v; return this; }
        public Builder domain(String v) { this.domain = v; return this; }

        public MemorySearchRequest build() {
            return new MemorySearchRequest(this);
        }
    }
}
