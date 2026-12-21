package com.jn.harness.governance.gateway;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.approval.ApprovalTask;
import com.jn.harness.governance.credential.CredentialClaims;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.trace.Tracer;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具执行网关：以强执行 phase 调用治理判定内核，放行后核销审批、核销一次性凭据，
 * 再以双标识（user_id + agent_id）下游上下文调用目标连接器，并记录判定与结果审计。
 */
public class ExecutionGateway {

    private static final int RESULT_SUMMARY_LIMIT = 300;

    private final GovernanceFacade facade;
    private final AuditService auditService;
    private final MetricsService metricsService;
    private final Tracer tracer;
    private final Map<String, ToolConnector> connectors = new ConcurrentHashMap<>();

    public ExecutionGateway(GovernanceFacade facade) {
        this(facade, null, null, null);
    }

    public ExecutionGateway(GovernanceFacade facade, AuditService auditService, MetricsService metricsService) {
        this(facade, auditService, metricsService, null);
    }

    public ExecutionGateway(GovernanceFacade facade, AuditService auditService, MetricsService metricsService,
                            Tracer tracer) {
        this.facade = facade;
        this.auditService = auditService;
        this.metricsService = metricsService;
        this.tracer = tracer;
    }

    public void registerConnector(String toolId, ToolConnector connector) {
        if (toolId == null || toolId.isBlank() || connector == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "下游连接器注册缺少工具标识或连接器实现");
        }
        connectors.put(toolId, connector);
    }

    public void unregisterConnector(String toolId) {
        connectors.remove(toolId);
    }

    public boolean hasConnector(String toolId) {
        return connectors.containsKey(toolId);
    }

    public GovernanceFacade facade() {
        return facade;
    }

    /**
     * 执行一次工具调用：治理判定 → 拒绝/审批短路 → 审批与凭据核销 → 下游连接器 → 审计。
     */
    public ToolExecutionOutcome execute(DecideRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求不能为空");
        }
        Subject subject = request.subject();
        String toolId = request.object().toolId();
        String executionId = effectiveExecutionId(request);
        DecideResult decision;
        try (Tracer.SpanHandle span = openDecisionSpan(request, subject, toolId, executionId)) {
            try {
                decision = facade.enforce(request);
            } catch (RuntimeException ex) {
                if (span != null) {
                    span.error(ex.getMessage());
                }
                throw ex;
            }
            if (span != null) {
                span.attribute("effect", decision.effect() == null ? "UNKNOWN" : decision.effect().name());
                if (decision.riskLevel() != null) {
                    span.attribute("riskLevel", decision.riskLevel().name());
                }
                if (decision.hitRing() != null) {
                    span.attribute("hitRing", decision.hitRing());
                }
                if (decision.hitRuleId() != null) {
                    span.attribute("hitRuleId", decision.hitRuleId());
                }
                if (decision.derivedAction() != null) {
                    span.attribute("derivedAction", decision.derivedAction().name());
                }
                if (decision.denied()) {
                    span.error(decision.reason());
                }
            }
        }
        auditDecision(request, decision);
        recordMetric(request, decision);

        if (decision.denied()) {
            ErrorCode code = decision.errorCode() == null ? ErrorCode.TOOL_REJECTED : decision.errorCode();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("toolId", request.object().toolId());
            details.put("hitRing", decision.hitRing() == null ? "unknown" : decision.hitRing());
            details.put("hitRuleId", decision.hitRuleId() == null ? "none" : decision.hitRuleId());
            details.put("denyRuleId", decision.denyRuleId() == null ? "none" : decision.denyRuleId());
            details.put("derivedAction", decision.derivedAction() == null ? "none" : decision.derivedAction().name());
            throw new HarnessException(code, decision.reason(), details);
        }
        if (decision.requiresApproval()) {
            ApprovalTask task = decision.approvalTaskId() == null
                    ? null : facade.approvals().get(decision.approvalTaskId());
            return new ToolExecutionOutcome(Effect.REQUIRE_APPROVAL, decision, null, null, task,
                    null, null, null);
        }

        ToolObject object = request.object();
        ToolConnector connector = connectors.get(toolId);
        if (connector == null) {
            throw new HarnessException(ErrorCode.TOOL_NOT_REGISTERED, "工具未提供下游连接器: " + toolId);
        }

        ApprovalTask consumedApproval = null;
        String approver = null;
        String approvalDecision = null;
        if (decision.approvalTaskId() != null) {
            consumedApproval = facade.approvals().consumeApproved(
                    decision.approvalTaskId(), subject.tenantId(), executionId, toolId);
            approver = consumedApproval.approver();
            approvalDecision = "APPROVED";
            auditApproval(request, consumedApproval, executionId);
        }

        if (decision.credential() == null) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "判定放行但未签发一次性执行凭据");
        }
        CredentialClaims claims = facade.credentials().consume(decision.credential().token(),
                CredentialService.audience(subject), toolId, request.traceId(), object.params());

        DownstreamContext downstream = new DownstreamContext(subject.userId(), subject.agentId(),
                subject.tenantId(), request.traceId(), subject.chainId(), subject.depth(), executionId);
        Object result;
        try (Tracer.SpanHandle callSpan = openToolCallSpan(request, subject, toolId, executionId)) {
            try {
                result = connector.execute(toolId, object.params(), downstream);
            } catch (RuntimeException ex) {
                if (callSpan != null) {
                    callSpan.attribute("success", false).error(ex.getMessage());
                }
                auditResult(request, downstream, null, ex);
                throw ex;
            }
            if (callSpan != null) {
                callSpan.attribute("success", true);
            }
        }
        auditResult(request, downstream, result, null);
        return new ToolExecutionOutcome(Effect.ALLOW, decision, result, downstream, consumedApproval,
                claims, approver, approvalDecision);
    }

    private Tracer.SpanHandle openDecisionSpan(DecideRequest request, Subject subject, String toolId,
                                               String executionId) {
        if (tracer == null) {
            return null;
        }
        Tracer.SpanHandle span = tracer.startDetached(Tracer.SPAN_TOOL_DECISION, request.traceId(),
                tracer.currentSpanId(), subject.tenantId(), executionId, subject.agentId());
        span.attribute("toolId", toolId);
        return span;
    }

    private Tracer.SpanHandle openToolCallSpan(DecideRequest request, Subject subject, String toolId,
                                               String executionId) {
        if (tracer == null) {
            return null;
        }
        Tracer.SpanHandle span = tracer.startChild(Tracer.SPAN_TOOL_CALL, request.traceId(),
                tracer.currentSpanId(), subject.tenantId(), executionId, subject.agentId());
        span.attribute("toolId", toolId);
        return span;
    }

    private void auditDecision(DecideRequest request, DecideResult decision) {
        if (auditService == null) {
            return;
        }
        Subject subject = request.subject();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("toolId", request.object().toolId());
        detail.put("effect", decision.effect() == null ? "UNKNOWN" : decision.effect().name());
        detail.put("riskLevel", decision.riskLevel() == null ? "unknown" : decision.riskLevel().name());
        detail.put("rawDeclaredAction", request.context().declaredAction() == null
                ? "NONE" : request.context().declaredAction());
        detail.put("derivedAction", decision.derivedAction() == null ? "NONE" : decision.derivedAction().name());
        detail.put("ringTrace", decision.ringTrace());
        detail.put("hitRing", decision.hitRing() == null ? "NONE" : decision.hitRing());
        detail.put("hitRuleId", decision.hitRuleId() == null ? "NONE" : decision.hitRuleId());
        detail.put("denyRuleId", decision.denyRuleId() == null ? "NONE" : decision.denyRuleId());
        detail.put("approvalTaskId", decision.approvalTaskId() == null ? "NONE" : decision.approvalTaskId());
        detail.put("reason", decision.reason() == null ? "" : decision.reason());
        if (decision.credential() != null) {
            detail.put("credentialJti", decision.credential().jti());
        }
        auditService.append(new AuditRecord(null, effectiveExecutionId(request), subject.tenantId(),
                subject.userId(), subject.agentId(), request.traceId(), AuditService.CATEGORY_TOOL_DECISION,
                null, null, "工具治理判定[" + decision.effect() + "]: " + request.object().toolId()
                        + " - " + decision.reason(), detail, List.of(), null, null, null, Instant.now()));
    }

    private void auditApproval(DecideRequest request, ApprovalTask task, String executionId) {
        if (auditService == null) {
            return;
        }
        Subject subject = request.subject();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("approvalTaskId", task.taskId());
        detail.put("toolId", task.toolId());
        detail.put("agentId", String.valueOf(task.agentId()));
        detail.put("approver", String.valueOf(task.approver()));
        detail.put("status", task.status().name());
        auditService.append(new AuditRecord(null, executionId, subject.tenantId(), subject.userId(),
                subject.agentId(), request.traceId(), AuditService.CATEGORY_APPROVAL, null, null,
                "人工审批通过并核销: " + task.toolId(), detail, List.of(), task.approver(),
                "APPROVED", null, Instant.now()));
    }

    private void auditResult(DecideRequest request, DownstreamContext downstream, Object result,
                             RuntimeException failure) {
        if (auditService == null) {
            return;
        }
        Subject subject = request.subject();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("toolId", request.object().toolId());
        detail.put("downstreamUserId", String.valueOf(downstream.userId()));
        detail.put("downstreamAgentId", String.valueOf(downstream.agentId()));
        detail.put("downstreamTenantId", String.valueOf(downstream.tenantId()));
        detail.put("success", failure == null);
        if (failure == null) {
            String text = result == null ? "null" : String.valueOf(result);
            detail.put("result", text.length() > RESULT_SUMMARY_LIMIT
                    ? text.substring(0, RESULT_SUMMARY_LIMIT) + "..." : text);
        } else {
            detail.put("error", failure.getMessage() == null ? failure.getClass().getName() : failure.getMessage());
        }
        auditService.append(new AuditRecord(null, downstream.executionId(), subject.tenantId(),
                subject.userId(), subject.agentId(), request.traceId(), AuditService.CATEGORY_TOOL_RESULT,
                null, null, failure == null
                        ? "工具执行完成: " + request.object().toolId()
                        : "工具执行失败: " + request.object().toolId() + " - " + failure.getMessage(),
                detail, List.of(), null, null, null, Instant.now()));
    }

    private void recordMetric(DecideRequest request, DecideResult decision) {
        if (metricsService == null) {
            return;
        }
        metricsService.recordToolDecision(request.subject().tenantId(), request.subject().agentId(),
                request.object().toolId(), decision.hitRing(), decision.allowed());
    }

    private static String effectiveExecutionId(DecideRequest request) {
        if (request.executionId() != null && !request.executionId().isBlank()) {
            return request.executionId();
        }
        return "exec-" + request.subject().agentId();
    }
}
