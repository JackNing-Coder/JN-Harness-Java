package com.jn.harness.memory.model;

import java.time.Instant;

/**
 * 记忆定位查询条件：按租户、会话（记录 sessionId 或来源会话标识）、层级、类型、业务域、密级上限、
 * 启停状态与过期时间过滤；任意字段为空表示不限制。
 */
public final class MemoryQuery {

    private final String tenantId;
    private final String sessionId;
    private final MemoryLayer layer;
    private final MemoryType type;
    private final String domain;
    private final MemoryClassification maxClassification;
    private final boolean includeInactive;
    private final Instant expiredBefore;

    private MemoryQuery(Builder builder) {
        this.tenantId = builder.tenantId;
        this.sessionId = builder.sessionId;
        this.layer = builder.layer;
        this.type = builder.type;
        this.domain = builder.domain;
        this.maxClassification = builder.maxClassification;
        this.includeInactive = builder.includeInactive;
        this.expiredBefore = builder.expiredBefore;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String tenantId() { return tenantId; }
    public String sessionId() { return sessionId; }
    public MemoryLayer layer() { return layer; }
    public MemoryType type() { return type; }
    public String domain() { return domain; }
    public MemoryClassification maxClassification() { return maxClassification; }
    public boolean includeInactive() { return includeInactive; }
    public Instant expiredBefore() { return expiredBefore; }

    /** 判断单条记录是否满足全部查询条件。 */
    public boolean matches(MemoryRecord record) {
        if (record == null) {
            return false;
        }
        if (notBlank(tenantId) && !tenantId.equals(record.tenantId())) {
            return false;
        }
        if (notBlank(sessionId)) {
            boolean sessionMatch = sessionId.equals(record.sessionId())
                    || sessionId.equals(record.sourceSessionId());
            if (!sessionMatch) {
                return false;
            }
        }
        if (layer != null && record.layer() != layer) {
            return false;
        }
        if (type != null && record.type() != type) {
            return false;
        }
        if (notBlank(domain) && !domain.equals(record.domain())) {
            return false;
        }
        if (maxClassification != null && !record.classification().visibleTo(maxClassification)) {
            return false;
        }
        if (!includeInactive && !record.active()) {
            return false;
        }
        if (expiredBefore != null) {
            if (record.expiresAt() == null || record.expiresAt().isAfter(expiredBefore)) {
                return false;
            }
        }
        return true;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    public static final class Builder {
        private String tenantId;
        private String sessionId;
        private MemoryLayer layer;
        private MemoryType type;
        private String domain;
        private MemoryClassification maxClassification;
        private boolean includeInactive;
        private Instant expiredBefore;

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder layer(MemoryLayer v) { this.layer = v; return this; }
        public Builder type(MemoryType v) { this.type = v; return this; }
        public Builder domain(String v) { this.domain = v; return this; }
        public Builder maxClassification(MemoryClassification v) { this.maxClassification = v; return this; }
        public Builder includeInactive(boolean v) { this.includeInactive = v; return this; }
        public Builder expiredBefore(Instant v) { this.expiredBefore = v; return this; }

        public MemoryQuery build() {
            return new MemoryQuery(this);
        }
    }
}
