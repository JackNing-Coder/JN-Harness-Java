package com.jn.harness.protocol.mcp;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.governance.model.Subject;

import java.util.Set;
import java.util.UUID;

/** MCP 请求上下文：承载调用方租户、用户、Agent、角色与授权信息，用于复用治理鉴权。 */
public record McpRequestContext(
        String tenantId,
        String userId,
        String agentId,
        ActorRole role,
        Set<String> permissions,
        Set<String> allowedTools,
        String traceId,
        String executionId,
        String chainId,
        int depth,
        long budget) {

    public McpRequestContext {
        userId = userId == null || userId.isBlank() ? "anonymous" : userId;
        agentId = agentId == null || agentId.isBlank() ? "mcp-client" : agentId;
        role = role == null ? ActorRole.TENANT_USER : role;
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        allowedTools = allowedTools == null ? Set.of("*") : Set.copyOf(allowedTools);
        traceId = traceId == null || traceId.isBlank() ? TraceContext.currentOrNew() : traceId;
        executionId = executionId == null || executionId.isBlank()
                ? "exec-" + UUID.randomUUID() : executionId;
        chainId = chainId == null || chainId.isBlank() ? "chain-" + UUID.randomUUID() : chainId;
        depth = Math.max(0, depth);
        budget = Math.max(0, budget);
    }

    public Subject subject() {
        return new Subject(userId, agentId, tenantId, role, chainId, depth, permissions, allowedTools, budget);
    }

    public boolean isToolAllowed(String toolId) {
        return allowedTools.contains("*") || allowedTools.contains(toolId);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String tenantId;
        private String userId = "anonymous";
        private String agentId = "mcp-client";
        private ActorRole role = ActorRole.TENANT_USER;
        private Set<String> permissions = Set.of();
        private Set<String> allowedTools = Set.of("*");
        private String traceId;
        private String executionId;
        private String chainId;
        private int depth;
        private long budget = 100;

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder userId(String v) { this.userId = v; return this; }
        public Builder agentId(String v) { this.agentId = v; return this; }
        public Builder role(ActorRole v) { this.role = v; return this; }
        public Builder permissions(Set<String> v) { this.permissions = v; return this; }
        public Builder allowedTools(Set<String> v) { this.allowedTools = v; return this; }
        public Builder traceId(String v) { this.traceId = v; return this; }
        public Builder executionId(String v) { this.executionId = v; return this; }
        public Builder chainId(String v) { this.chainId = v; return this; }
        public Builder depth(int v) { this.depth = v; return this; }
        public Builder budget(long v) { this.budget = v; return this; }

        public McpRequestContext build() {
            if (tenantId == null || tenantId.isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 请求上下文缺少租户标识",
                        java.util.Map.of("field", "tenantId"));
            }
            return new McpRequestContext(tenantId, userId, agentId, role, permissions, allowedTools,
                    traceId, executionId, chainId, depth, budget);
        }
    }
}
