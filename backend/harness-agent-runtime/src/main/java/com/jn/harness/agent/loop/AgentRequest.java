package com.jn.harness.agent.loop;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Agent 执行请求：租户、用户、Agent、会话与任务输入，以及可选的迭代上限、token 预算、
 * 超时、取消信号主体授权信息。未显式设置的资源约束继承垂直 Agent 定义中的默认值。
 */
public final class AgentRequest {

    private final String tenantId;
    private final String userId;
    private final String agentId;
    private final String sessionId;
    private final String executionId;
    private final String input;
    private final String traceId;
    private final String chainId;
    private final int depth;
    private final int budget;
    private final ActorRole role;
    private final Set<String> permissions;
    private final Set<String> allowedTools;
    private final int maxIterations;
    private final int tokenBudget;
    private final Duration timeout;
    private final CancelSignal cancelSignal;
    private final String logicalModel;

    private AgentRequest(Builder b) {
        this.tenantId = b.tenantId;
        this.userId = b.userId;
        this.agentId = b.agentId;
        this.sessionId = b.sessionId == null || b.sessionId.isBlank()
                ? "sess-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : b.sessionId;
        this.executionId = b.executionId == null || b.executionId.isBlank() ? null : b.executionId;
        this.input = b.input;
        this.traceId = b.traceId;
        this.chainId = b.chainId;
        this.depth = b.depth;
        this.budget = b.budget;
        this.role = b.role;
        this.permissions = Set.copyOf(b.permissions);
        this.allowedTools = Set.copyOf(b.allowedTools);
        this.maxIterations = b.maxIterations;
        this.tokenBudget = b.tokenBudget;
        this.timeout = b.timeout;
        this.cancelSignal = b.cancelSignal;
        this.logicalModel = b.logicalModel == null || b.logicalModel.isBlank() ? null : b.logicalModel;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static AgentRequest of(String tenantId, String userId, String agentId, String input) {
        return builder().tenantId(tenantId).userId(userId).agentId(agentId).input(input).build();
    }

    public String tenantId() { return tenantId; }
    public String userId() { return userId; }
    public String agentId() { return agentId; }
    public String sessionId() { return sessionId; }
    /** 调用方预指定的执行标识（用于执行前订阅事件流）；为空时由引擎自动生成。 */
    public String executionId() { return executionId; }
    public String input() { return input; }
    public String traceId() { return traceId; }
    /** 委派链路标识；为空时由引擎生成新的链路标识。 */
    public String chainId() { return chainId; }
    /** 委派链深；根执行为 0，每次委派递增。 */
    public int depth() { return depth; }
    /** 任务预算；根执行默认 100，委派时经衰减收窄。 */
    public int budget() { return budget; }
    public ActorRole role() { return role; }
    public Set<String> permissions() { return permissions; }
    public Set<String> allowedTools() { return allowedTools; }
    /** 显式迭代上限；0 表示继承垂直 Agent 定义默认值。 */
    public int maxIterations() { return maxIterations; }
    /** 显式 token 预算；0 表示继承垂直 Agent 定义默认值。 */
    public int tokenBudget() { return tokenBudget; }
    /** 显式执行超时；null 表示继承垂直 Agent 定义默认值。 */
    public Duration timeout() { return timeout; }
    public CancelSignal cancelSignal() { return cancelSignal; }
    /** 可选逻辑模型覆盖；为空时使用 Agent 定义中的默认逻辑模型。 */
    public String logicalModel() { return logicalModel; }

    public static final class Builder {
        private String tenantId;
        private String userId = "anonymous";
        private String agentId;
        private String sessionId;
        private String executionId;
        private String input;
        private String traceId;
        private String chainId;
        private int depth;
        private int budget = 100;
        private ActorRole role = ActorRole.TENANT_USER;
        private Set<String> permissions = Set.of();
        private Set<String> allowedTools = Set.of("*");
        private int maxIterations;
        private int tokenBudget;
        private Duration timeout;
        private CancelSignal cancelSignal = new CancelSignal();
        private String logicalModel;

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder userId(String v) { this.userId = v == null || v.isBlank() ? "anonymous" : v; return this; }
        public Builder agentId(String v) { this.agentId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder executionId(String v) { this.executionId = v; return this; }
        public Builder input(String v) { this.input = v; return this; }
        public Builder traceId(String v) { this.traceId = v; return this; }
        public Builder chainId(String v) { this.chainId = v; return this; }
        public Builder depth(int v) { this.depth = Math.max(0, v); return this; }
        public Builder budget(int v) { this.budget = Math.max(0, v); return this; }
        public Builder role(ActorRole v) { this.role = v == null ? ActorRole.TENANT_USER : v; return this; }
        public Builder permissions(Set<String> v) { this.permissions = v == null ? Set.of() : v; return this; }
        public Builder allowedTools(Set<String> v) { this.allowedTools = v == null ? Set.of("*") : v; return this; }
        public Builder maxIterations(int v) { this.maxIterations = Math.max(0, v); return this; }
        public Builder tokenBudget(int v) { this.tokenBudget = Math.max(0, v); return this; }
        public Builder timeout(Duration v) { this.timeout = v; return this; }
        public Builder cancelSignal(CancelSignal v) { this.cancelSignal = v == null ? new CancelSignal() : v; return this; }
        public Builder logicalModel(String v) { this.logicalModel = v; return this; }

        public AgentRequest build() {
            Map<String, Object> details = new LinkedHashMap<>();
            if (tenantId == null || tenantId.isBlank()) {
                details.put("field", "tenantId");
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求缺少租户标识", details);
            }
            if (agentId == null || agentId.isBlank()) {
                details.put("field", "agentId");
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求缺少 Agent 标识", details);
            }
            if (input == null || input.isBlank()) {
                details.put("field", "input");
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求缺少任务输入", details);
            }
            return new AgentRequest(this);
        }
    }
}
