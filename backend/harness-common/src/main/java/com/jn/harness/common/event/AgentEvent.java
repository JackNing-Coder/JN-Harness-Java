package com.jn.harness.common.event;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 结构化执行事件，携带执行、会话与租户标识，供流式订阅与协议映射使用。 */
public final class AgentEvent {

    private final long seq;
    private final String executionId;
    private final String sessionId;
    private final String tenantId;
    private final String agentId;
    private final String traceId;
    private final AgentEventType type;
    private final Instant timestamp;
    private final Map<String, Object> payload;

    private AgentEvent(Builder b) {
        this.seq = b.seq;
        this.executionId = b.executionId;
        this.sessionId = b.sessionId;
        this.tenantId = b.tenantId;
        this.agentId = b.agentId;
        this.traceId = b.traceId;
        this.type = b.type;
        this.timestamp = b.timestamp;
        this.payload = Map.copyOf(b.payload);
    }

    public static Builder builder() {
        return new Builder();
    }

    public AgentEvent withSeq(long newSeq) {
        Builder b = builder()
                .seq(newSeq)
                .executionId(executionId)
                .sessionId(sessionId)
                .tenantId(tenantId)
                .agentId(agentId)
                .traceId(traceId)
                .type(type)
                .timestamp(timestamp);
        payload.forEach(b::payload);
        return b.build();
    }

    public long seq() { return seq; }
    public String executionId() { return executionId; }
    public String sessionId() { return sessionId; }
    public String tenantId() { return tenantId; }
    public String agentId() { return agentId; }
    public String traceId() { return traceId; }
    public AgentEventType type() { return type; }
    public Instant timestamp() { return timestamp; }
    public Map<String, Object> payload() { return payload; }

    public static final class Builder {
        private long seq;
        private String executionId;
        private String sessionId;
        private String tenantId;
        private String agentId;
        private String traceId;
        private AgentEventType type;
        private Instant timestamp = Instant.now();
        private final Map<String, Object> payload = new LinkedHashMap<>();

        public Builder seq(long v) { this.seq = v; return this; }
        public Builder executionId(String v) { this.executionId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder agentId(String v) { this.agentId = v; return this; }
        public Builder traceId(String v) { this.traceId = v; return this; }
        public Builder type(AgentEventType v) { this.type = v; return this; }
        public Builder timestamp(Instant v) { this.timestamp = v; return this; }
        public Builder payload(String key, Object value) {
            if (value != null) {
                this.payload.put(key, value);
            }
            return this;
        }
        public Builder payload(Map<String, Object> values) {
            if (values != null) {
                values.forEach(this::payload);
            }
            return this;
        }

        public AgentEvent build() {
            return new AgentEvent(this);
        }
    }
}
