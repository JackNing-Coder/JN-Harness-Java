package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.gateway.ToolExecutionOutcome;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.observability.trace.Tracer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 工具治理中间件：接管 onActing 阶段，把 Agent 的工具调用统一接入可插拔注册表、
 * 可见性约束与强执行判定网关（策略八环 + 一次性执行凭据核销 + 下游双标识透传）；
 * 所有失败（未注册、已停用、L3 禁止、治理拒绝、需人工审批、执行异常）都转换为结构化观察反馈给模型，
 * 并仅对可重试错误执行有限次重试。
 */
public class ToolGovernanceMiddleware implements AgentMiddleware {

    private final AgentToolRegistry registry;
    private final RetryPolicy retryPolicy;
    private final ToolApprovalInterceptor approvalInterceptor;
    private final Tracer tracer;

    public ToolGovernanceMiddleware(AgentToolRegistry registry, RetryPolicy retryPolicy) {
        this(registry, retryPolicy, null, null);
    }

    public ToolGovernanceMiddleware(AgentToolRegistry registry) {
        this(registry, RetryPolicy.defaults(), null, null);
    }

    public ToolGovernanceMiddleware(AgentToolRegistry registry, RetryPolicy retryPolicy,
                                   ToolApprovalInterceptor approvalInterceptor) {
        this(registry, retryPolicy, approvalInterceptor, null);
    }

    public ToolGovernanceMiddleware(AgentToolRegistry registry, RetryPolicy retryPolicy,
                                   ToolApprovalInterceptor approvalInterceptor, Tracer tracer) {
        this.registry = registry;
        this.retryPolicy = retryPolicy == null ? RetryPolicy.defaults() : retryPolicy;
        this.approvalInterceptor = approvalInterceptor;
        this.tracer = tracer;
    }

    @Override
    public void onActing(ActingContext context) {
        if (context.requests().isEmpty()) {
            return;
        }
        context.markHandled();
        AgentState state = context.state();
        for (ToolCallRequest call : context.requests()) {
            if (state.isCancelled()) {
                context.addObservation(ToolObservation.failed(call.callId(), call.toolId(),
                        ErrorCode.CANCELLED.name(), "执行已取消，跳过工具调用",
                        Map.of("retryable", false)));
                continue;
            }
            context.addObservation(executeOne(state, call));
        }
    }

    private ToolObservation executeOne(AgentState state, ToolCallRequest call) {
        String toolId = call.toolId();
        Optional<AgentToolRegistry.Entry> entryOpt = registry.find(toolId);
        if (entryOpt.isEmpty()
                || !AgentToolRegistry.isTenantOwned(entryOpt.get(), state.executionContext().tenantId())) {
            return precheckFailure(state, call, ErrorCode.TOOL_NOT_REGISTERED, "工具不存在或当前租户不可用: " + toolId);
        }
        if (registry.isPlanOnly(toolId)) {
            return precheckFailure(state, call, ErrorCode.TOOL_L3_FORBIDDEN, "L3 高危工具仅计划输出，禁止执行: " + toolId);
        }
        Optional<ToolDefinition> currentOpt = registry.currentDefinition(toolId);
        if (currentOpt.isEmpty()) {
            return precheckFailure(state, call, ErrorCode.TOOL_NOT_REGISTERED, "工具不存在或未注册: " + toolId);
        }
        ToolDefinition current = currentOpt.get();
        if (!current.enabled()) {
            return precheckFailure(state, call, ErrorCode.TOOL_DISABLED, "工具已停用，禁止调用: " + toolId);
        }
        if (!AgentToolRegistry.configuredAllows(state.definition().tools(), toolId)) {
            return precheckFailure(state, call, ErrorCode.TOOL_REJECTED,
                    "工具不在当前 Agent 配置的工具集合内: " + toolId);
        }
        if (!state.executionContext().isToolAllowed(toolId)) {
            return precheckFailure(state, call, ErrorCode.FORBIDDEN, "工具不在当前执行允许的工具集合内: " + toolId);
        }

        DecideRequest decideRequest = new DecideRequest(state.subject(),
                ToolObject.of(toolId, call.arguments()), DecisionContext.standard(),
                state.executionContext().traceId(), state.executionContext().executionId());
        int attempt = 0;
        while (true) {
            attempt++;
            if (state.isCancelled()) {
                return failure(call, ErrorCode.CANCELLED, "执行已取消，跳过工具调用", attempt, false,
                        Map.of("attempts", attempt));
            }
            try {
                ToolExecutionOutcome outcome = registry.gateway().execute(decideRequest);
                return toObservation(state, call, outcome, attempt);
            } catch (HarnessException ex) {
                boolean retryable = ex.errorCode().retryable();
                if (retryable && attempt < retryPolicy.maxAttempts() && !state.isCancelled()) {
                    retryPolicy.pause(attempt);
                    continue;
                }
                boolean retriesExhausted = retryable && attempt >= retryPolicy.maxAttempts() && attempt > 1;
                Map<String, Object> details = new LinkedHashMap<>();
                ex.details().forEach(details::put);
                if (retriesExhausted) {
                    details.put("retriesExhausted", true);
                }
                return failure(call, ex.errorCode(),
                        ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage(),
                        attempt, retryable, details);
            } catch (RuntimeException ex) {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                return failure(call, ErrorCode.INTERNAL_ERROR, message, attempt, false, Map.of());
            }
        }
    }

    private ToolObservation precheckFailure(AgentState state, ToolCallRequest call, ErrorCode code,
                                            String message) {
        recordRejectedDecisionSpan(state, call, code, message);
        return failure(call, code, message, 0, false, Map.of());
    }

    private void recordRejectedDecisionSpan(AgentState state, ToolCallRequest call, ErrorCode code,
                                            String message) {
        if (tracer == null) {
            return;
        }
        ExecutionContext ctx = state.executionContext();
        try (Tracer.SpanHandle span = tracer.startDetached(Tracer.SPAN_TOOL_DECISION, ctx.traceId(),
                tracer.currentSpanId(), ctx.tenantId(), ctx.executionId(), ctx.agentId())) {
            span.attribute("toolId", call.toolId())
                    .attribute("effect", "REJECT")
                    .attribute("errorCode", code.name())
                    .error(message);
        }
    }

    private ToolObservation toObservation(AgentState state, ToolCallRequest call, ToolExecutionOutcome outcome,
                                          int attempt) {
        String toolId = call.toolId();
        if (outcome.effect() == Effect.REQUIRE_APPROVAL) {
            String taskId = outcome.approvalTask() != null
                    ? outcome.approvalTask().taskId()
                    : (outcome.decision() == null ? null : outcome.decision().approvalTaskId());
            String riskLevel = outcome.decision() == null || outcome.decision().riskLevel() == null
                    ? null : outcome.decision().riskLevel().name();
            if (approvalInterceptor != null && taskId != null) {
                ToolApprovalDecision decision = approvalInterceptor.onApprovalRequired(new ToolApprovalRequest(
                        state, call, taskId, "L2 高风险工具需要人工审批", riskLevel,
                        state.executionContext().executionId(), state.executionContext().tenantId(),
                        state.executionContext().agentId()));
                if (decision != null) {
                    return handleApprovalDecision(state, call, taskId, riskLevel, decision, attempt);
                }
            }
            Map<String, Object> metadata = baseMetadata(call, attempt);
            metadata.put("effect", Effect.REQUIRE_APPROVAL.name());
            metadata.put("approvalStatus", "WAITING_APPROVAL");
            if (taskId != null) {
                metadata.put("approvalTaskId", taskId);
            }
            if (riskLevel != null) {
                metadata.put("riskLevel", riskLevel);
            }
            String message = "工具调用需要人工审批"
                    + (taskId == null ? "" : "，审批任务标识: " + taskId);
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.APPROVAL_REQUIRED.name(),
                    message, metadata);
        }
        return toAllowedObservation(call, outcome, attempt);
    }

    private ToolObservation handleApprovalDecision(AgentState state, ToolCallRequest call, String taskId,
                                                   String riskLevel, ToolApprovalDecision decision, int attempt) {
        String toolId = call.toolId();
        if (tracer == null) {
            return doHandleApprovalDecision(state, call, taskId, riskLevel, decision, attempt);
        }
        ExecutionContext ctx = state.executionContext();
        try (Tracer.SpanHandle span = tracer.startChild(Tracer.SPAN_APPROVAL_CONFIRM, ctx.traceId(),
                tracer.currentSpanId(), ctx.tenantId(), ctx.executionId(), ctx.agentId())) {
            span.attribute("toolId", toolId);
            if (taskId != null) {
                span.attribute("approvalTaskId", taskId);
            }
            span.attribute("decision", decision.action().name());
            if (decision.approver() != null) {
                span.attribute("approver", decision.approver());
            }
            try {
                ToolObservation observation = doHandleApprovalDecision(state, call, taskId, riskLevel,
                        decision, attempt);
                if (!observation.success()) {
                    span.error(observation.errorCode());
                }
                return observation;
            } catch (RuntimeException ex) {
                span.error(ex.getMessage());
                throw ex;
            }
        }
    }

    private ToolObservation doHandleApprovalDecision(AgentState state, ToolCallRequest call, String taskId,
                                                     String riskLevel, ToolApprovalDecision decision, int attempt) {
        String toolId = call.toolId();
        Map<String, Object> details = new LinkedHashMap<>();
        if (riskLevel != null) {
            details.put("riskLevel", riskLevel);
        }
        if (decision.approver() != null) {
            details.put("approver", decision.approver());
        }
        String reason = decision.reason() == null ? "" : decision.reason();
        String taskHint = taskId == null ? "" : "(审批任务: " + taskId + ")";
        return switch (decision.action()) {
            case REJECTED -> failure(call, ErrorCode.APPROVAL_REJECTED, reason + taskHint, attempt, false, details);
            case TIMEOUT -> failure(call, ErrorCode.APPROVAL_TIMEOUT, reason + taskHint, attempt, false, details);
            case INTERRUPTED -> failure(call, ErrorCode.CANCELLED, reason + taskHint, attempt, false, details);
            case APPROVED -> {
                DecideRequest approvedRequest = new DecideRequest(state.subject(),
                        ToolObject.of(toolId, call.arguments()),
                        DecisionContext.standard().withApprovalTask(taskId),
                        state.executionContext().traceId(), state.executionContext().executionId());
                ToolExecutionOutcome approvedOutcome = registry.gateway().execute(approvedRequest);
                if (approvedOutcome.effect() == Effect.ALLOW) {
                    yield toAllowedObservation(call, approvedOutcome, attempt);
                }
                yield failure(call, ErrorCode.APPROVAL_REQUIRED,
                        "审批通过后仍未放行工具调用: " + toolId + taskHint, attempt, false, details);
            }
        };
    }

    private ToolObservation toAllowedObservation(ToolCallRequest call, ToolExecutionOutcome outcome, int attempt) {
        String toolId = call.toolId();
        Map<String, Object> metadata = baseMetadata(call, attempt);
        metadata.put("effect", Effect.ALLOW.name());
        if (outcome.decision() != null && outcome.decision().riskLevel() != null) {
            metadata.put("riskLevel", outcome.decision().riskLevel().name());
        }
        if (outcome.decision() != null && outcome.decision().hitRuleId() != null) {
            metadata.put("hitRuleId", outcome.decision().hitRuleId());
        }
        if (outcome.claims() != null && outcome.claims().jti() != null) {
            metadata.put("credentialJti", outcome.claims().jti());
        }
        if (outcome.approver() != null) {
            metadata.put("approver", outcome.approver());
        }
        if (outcome.approvalDecision() != null) {
            metadata.put("approvalDecision", outcome.approvalDecision());
        }
        Object result = outcome.result();
        if (result instanceof Map<?, ?> resultMap) {
            Object evidence = resultMap.get("evidence");
            if (evidence instanceof List<?> evidenceList && !evidenceList.isEmpty()) {
                List<Object> cleaned = new ArrayList<>();
                for (Object item : evidenceList) {
                    if (item != null) {
                        cleaned.add(item);
                    }
                }
                if (!cleaned.isEmpty()) {
                    metadata.put("evidence", List.copyOf(cleaned));
                }
            }
        }
        return ToolObservation.succeeded(call.callId(), toolId, renderResult(result), metadata);
    }

    private static ToolObservation failure(ToolCallRequest call, ErrorCode code, String message,
                                           int attempts, boolean retryable, Map<String, Object> details) {
        Map<String, Object> metadata = baseMetadata(call, attempts);
        metadata.put("retryable", retryable);
        if (details != null) {
            details.forEach((key, value) -> {
                if (key != null && value != null) {
                    metadata.putIfAbsent(key, value);
                }
            });
        }
        return ToolObservation.failed(call.callId(), call.toolId(), code.name(), message, metadata);
    }

    private static Map<String, Object> baseMetadata(ToolCallRequest call, int attempts) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("toolId", call.toolId());
        metadata.put("attempts", attempts);
        return metadata;
    }

    public static String renderResult(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence text) {
            return text.toString();
        }
        if (result instanceof Map<?, ?> || result instanceof Iterable<?>) {
            return JsonUtils.toJson(result);
        }
        return String.valueOf(result);
    }
}
