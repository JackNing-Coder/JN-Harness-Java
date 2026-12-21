package com.jn.harness.protocol.agui;

import com.jn.harness.common.context.ActorRole;

import java.time.Duration;
import java.util.Set;

/** AG-UI 运行请求：工作台发起一次 Agent 执行所需的参数。 */
public record AgUiRunRequest(
        String tenantId,
        String userId,
        String agentId,
        String input,
        String sessionId,
        String executionId,
        String traceId,
        ActorRole role,
        Set<String> permissions,
        Set<String> allowedTools,
        Integer maxIterations,
        Integer tokenBudget,
        Duration timeout) {

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String tenantId;
        private String userId = "anonymous";
        private String agentId;
        private String input;
        private String sessionId;
        private String executionId;
        private String traceId;
        private ActorRole role = ActorRole.TENANT_USER;
        private Set<String> permissions = Set.of();
        private Set<String> allowedTools = Set.of("*");
        private Integer maxIterations;
        private Integer tokenBudget;
        private Duration timeout;

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder userId(String v) { this.userId = v; return this; }
        public Builder agentId(String v) { this.agentId = v; return this; }
        public Builder input(String v) { this.input = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder executionId(String v) { this.executionId = v; return this; }
        public Builder traceId(String v) { this.traceId = v; return this; }
        public Builder role(ActorRole v) { this.role = v; return this; }
        public Builder permissions(Set<String> v) { this.permissions = v; return this; }
        public Builder allowedTools(Set<String> v) { this.allowedTools = v; return this; }
        public Builder maxIterations(Integer v) { this.maxIterations = v; return this; }
        public Builder tokenBudget(Integer v) { this.tokenBudget = v; return this; }
        public Builder timeout(Duration v) { this.timeout = v; return this; }

        public AgUiRunRequest build() {
            return new AgUiRunRequest(tenantId, userId, agentId, input, sessionId, executionId, traceId,
                    role, permissions, allowedTools, maxIterations, tokenBudget, timeout);
        }
    }
}
