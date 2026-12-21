package com.jn.harness.common.context;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 一次执行的不可变上下文。租户、用户、Agent、会话、链路、深度与预算随执行创建后固定，
 * 子调用只能通过 {@link #derive} 生成新的上下文实例，避免跨执行共享可变状态。
 */
public final class ExecutionContext {

    private final String executionId;
    private final String tenantId;
    private final String userId;
    private final String agentId;
    private final String sessionId;
    private final String traceId;
    private final String chainId;
    private final int depth;
    private final int budget;
    private final Set<String> permissions;
    private final Set<String> allowedTools;
    private final ActorRole role;
    private final Map<String, String> attributes;

    private ExecutionContext(Builder b) {
        this.executionId = b.executionId;
        this.tenantId = b.tenantId;
        this.userId = b.userId;
        this.agentId = b.agentId;
        this.sessionId = b.sessionId;
        this.traceId = b.traceId;
        this.chainId = b.chainId;
        this.depth = b.depth;
        this.budget = b.budget;
        this.permissions = Set.copyOf(b.permissions);
        this.allowedTools = Set.copyOf(b.allowedTools);
        this.role = b.role;
        this.attributes = Map.copyOf(b.attributes);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 创建一次根执行的上下文，executionId 与 traceId 缺省时自动生成。 */
    public static ExecutionContext root(String tenantId, String userId, String agentId, String sessionId) {
        return builder()
                .executionId("exec-" + UUID.randomUUID())
                .tenantId(tenantId)
                .userId(userId)
                .agentId(agentId)
                .sessionId(sessionId)
                .traceId(UUID.randomUUID().toString().replace("-", ""))
                .chainId("chain-" + UUID.randomUUID())
                .depth(0)
                .budget(100)
                .role(ActorRole.TENANT_USER)
                .build();
    }

    /** 基于当前上下文派生新执行（保持租户、用户、链路与 trace），并允许覆盖指定字段。 */
    public Builder derive() {
        return new Builder()
                .executionId("exec-" + UUID.randomUUID())
                .tenantId(tenantId)
                .userId(userId)
                .agentId(agentId)
                .sessionId(sessionId)
                .traceId(traceId)
                .chainId(chainId)
                .depth(depth)
                .budget(budget)
                .permissions(permissions)
                .allowedTools(allowedTools)
                .role(role)
                .attributes(attributes);
    }

    public String executionId() { return executionId; }
    public String tenantId() { return tenantId; }
    public String userId() { return userId; }
    public String agentId() { return agentId; }
    public String sessionId() { return sessionId; }
    public String traceId() { return traceId; }
    public String chainId() { return chainId; }
    public int depth() { return depth; }
    public int budget() { return budget; }
    public Set<String> permissions() { return permissions; }
    public Set<String> allowedTools() { return allowedTools; }
    public ActorRole role() { return role; }
    public Map<String, String> attributes() { return attributes; }

    public boolean hasPermission(String permission) {
        return permissions.contains("*") || permissions.contains(permission);
    }

    public boolean isToolAllowed(String toolId) {
        return allowedTools.contains("*") || allowedTools.contains(toolId);
    }

    public static final class Builder {
        private String executionId = "exec-" + UUID.randomUUID();
        private String tenantId;
        private String userId;
        private String agentId;
        private String sessionId;
        private String traceId = UUID.randomUUID().toString().replace("-", "");
        private String chainId = "chain-" + UUID.randomUUID();
        private int depth;
        private int budget = 100;
        private Set<String> permissions = Set.of();
        private Set<String> allowedTools = Set.of("*");
        private ActorRole role = ActorRole.TENANT_USER;
        private Map<String, String> attributes = Map.of();

        public Builder executionId(String v) { this.executionId = v; return this; }
        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder userId(String v) { this.userId = v; return this; }
        public Builder agentId(String v) { this.agentId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder traceId(String v) { this.traceId = v; return this; }
        public Builder chainId(String v) { this.chainId = v; return this; }
        public Builder depth(int v) { this.depth = v; return this; }
        public Builder budget(int v) { this.budget = Math.max(0, v); return this; }
        public Builder permissions(Set<String> v) { this.permissions = v == null ? Set.of() : v; return this; }
        public Builder allowedTools(Set<String> v) { this.allowedTools = v == null ? Set.of() : v; return this; }
        public Builder role(ActorRole v) { this.role = v; return this; }
        public Builder attributes(Map<String, String> v) { this.attributes = v == null ? Map.of() : v; return this; }

        public ExecutionContext build() {
            if (tenantId == null || tenantId.isBlank()) {
                throw new IllegalArgumentException("tenantId 不能为空");
            }
            return new ExecutionContext(this);
        }
    }
}
