package com.jn.harness.protocol.a2a;

import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.decay.DelegationResult;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A2A 任务服务：发送任务时经权限衰减服务收窄工具/权限/预算并继承链路标识，
 * 把来源 Agent、租户、trace 与衰减后上下文传播给目标 Agent；目标不可用、超时或执行失败
 * 时返回携带失败节点与原因的失败任务，不向调用方抛出异常。
 */
public class A2ATaskService {

    private final AgentRuntimeService runtime;
    private final DecayService decay;
    private final ProtocolCallGuard guard;
    private final Duration taskTimeout;
    private final Tracer tracer;
    private final Map<String, A2ATask> tasks = new ConcurrentHashMap<>();

    public A2ATaskService(AgentRuntimeService runtime, DecayService decay) {
        this(runtime, decay, new ProtocolCallGuard("a2a"), ProtocolTimeoutConfig.DEFAULT_A2A_TIMEOUT, null);
    }

    public A2ATaskService(AgentRuntimeService runtime, DecayService decay, ProtocolCallGuard guard,
                          Duration taskTimeout) {
        this(runtime, decay, guard, taskTimeout, null);
    }

    public A2ATaskService(AgentRuntimeService runtime, DecayService decay, ProtocolCallGuard guard,
                          Duration taskTimeout, Tracer tracer) {
        if (runtime == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 任务服务缺少 Agent 运行时");
        }
        this.runtime = runtime;
        this.decay = decay == null ? new DecayService() : decay;
        this.guard = guard == null ? new ProtocolCallGuard("a2a") : guard;
        this.taskTimeout = taskTimeout == null || taskTimeout.isZero() || taskTimeout.isNegative()
                ? ProtocolTimeoutConfig.DEFAULT_A2A_TIMEOUT : taskTimeout;
        this.tracer = tracer;
    }

    public AgentRuntimeService runtime() {
        return runtime;
    }

    public DecayService decay() {
        return decay;
    }

    public A2ATask sendTask(ExecutionContext parentContext, String targetAgentId, String input) {
        return sendTask(parentContext, targetAgentId, input, parentContext == null ? 100L : parentContext.budget(),
                null, null, null);
    }

    public A2ATask sendTask(ExecutionContext parentContext, String targetAgentId, String input,
                            long requestedBudget, Set<String> requestedTools,
                            Set<String> requestedPermissions) {
        return sendTask(parentContext, targetAgentId, input, requestedBudget, requestedTools,
                requestedPermissions, null);
    }

    /**
     * 发送 A2A 任务：先经 decay 收窄权限与预算，再以子上下文执行目标 Agent，
     * 记录任务并返回最终结果（失败时包含失败节点、原因与错误码）。
     */
    public A2ATask sendTask(ExecutionContext parentContext, String targetAgentId, String input,
                            long requestedBudget, Set<String> requestedTools,
                            Set<String> requestedPermissions, String parentTaskId) {
        if (parentContext == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 任务缺少父执行上下文");
        }
        if (targetAgentId == null || targetAgentId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 任务缺少目标 Agent 标识");
        }
        if (input == null || input.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 任务缺少输入内容");
        }

        Subject parentSubject = AgentToolRegistry.subjectOf(parentContext);
        long budget = requestedBudget > 0 ? requestedBudget : parentSubject.budget();
        DelegationResult delegation = decay.delegate(parentSubject, targetAgentId, budget,
                requestedTools, requestedPermissions);
        Subject child = delegation.child();

        String taskId = "a2a-" + UUID.randomUUID();
        String executionId = "exec-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        A2ATask submitted = new A2ATask(taskId, child.chainId(), parentTaskId, parentContext.agentId(),
                targetAgentId, parentContext.tenantId(), parentContext.userId(), parentContext.traceId(),
                executionId, child.depth(), child.budget(), child.permissions(), child.allowedTools(),
                A2ATaskStatus.SUBMITTED, input, null, null, null, null, now, 0L);
        tasks.put(taskId, submitted);

        try {
            AgentRequest request = AgentRequest.builder()
                    .tenantId(parentContext.tenantId())
                    .userId(parentContext.userId())
                    .agentId(targetAgentId)
                    .input(input)
                    .traceId(parentContext.traceId())
                    .executionId(executionId)
                    .chainId(child.chainId())
                    .depth(child.depth())
                    .budget((int) Math.min(Integer.MAX_VALUE, child.budget()))
                    .role(child.role())
                    .permissions(child.permissions())
                    .allowedTools(child.allowedTools())
                    .build();
            String parentSpanId = tracer == null ? null : tracer.currentSpanId();
            AgentResult result = guard.call("A2A", "task.send:" + targetAgentId, taskTimeout, () -> {
                if (tracer == null) {
                    return runtime.execute(request);
                }
                try (Tracer.SpanHandle span = tracer.startChild(Tracer.SPAN_A2A_CALL,
                        parentContext.traceId(), parentSpanId, parentContext.tenantId(), executionId,
                        targetAgentId)) {
                    span.attribute("targetAgentId", targetAgentId).attribute("taskId", taskId);
                    try {
                        AgentResult targetResult = runtime.execute(request);
                        span.attribute("status", targetResult.status().name());
                        return targetResult;
                    } catch (RuntimeException ex) {
                        span.error(ex.getMessage());
                        throw ex;
                    }
                }
            });
            A2ATask finished;
            if (result.succeeded()) {
                finished = submitted.withCompleted(result.conclusion(), System.currentTimeMillis());
            } else {
                String reason = result.terminationReason() == null || result.terminationReason().isBlank()
                        ? "目标 Agent 执行未成功: " + result.status() : result.terminationReason();
                String errorCode = result.errorCode() == null || result.errorCode().isBlank()
                        ? "A2A_TARGET_FAILED" : result.errorCode();
                finished = submitted.withFailed(targetAgentId, reason, errorCode, System.currentTimeMillis());
            }
            tasks.put(taskId, finished);
            return finished;
        } catch (HarnessException ex) {
            String message = ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage();
            A2ATask failed = submitted.withFailed(targetAgentId, message, ex.errorCode().name(),
                    System.currentTimeMillis());
            tasks.put(taskId, failed);
            return failed;
        } catch (RuntimeException ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            A2ATask failed = submitted.withFailed(targetAgentId, message, ErrorCode.INTERNAL_ERROR.name(),
                    System.currentTimeMillis());
            tasks.put(taskId, failed);
            return failed;
        }
    }

    /** 基于父上下文与任务记录重建子执行上下文：沿用链路标识与 trace，收敛到任务衰减后的权限与预算。 */
    public ExecutionContext delegatedContext(A2ATask task, ExecutionContext parentContext) {
        if (task == null || parentContext == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "重建委派上下文缺少任务或父上下文");
        }
        return parentContext.derive()
                .executionId(task.executionId())
                .agentId(task.targetAgentId())
                .depth(task.depth())
                .budget((int) Math.min(Integer.MAX_VALUE, task.budget()))
                .permissions(task.permissions())
                .allowedTools(task.allowedTools())
                .build();
    }

    public Optional<A2ATask> findTask(String tenantId, String taskId) {
        if (tenantId == null || tenantId.isBlank() || taskId == null || taskId.isBlank()) {
            return Optional.empty();
        }
        A2ATask task = tasks.get(taskId);
        if (task == null || !tenantId.equals(task.tenantId())) {
            return Optional.empty();
        }
        return Optional.of(task);
    }

    public A2ATask requireTask(String tenantId, String taskId) {
        return findTask(tenantId, taskId).orElseThrow(() -> {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("taskId", String.valueOf(taskId));
            details.put("tenantId", String.valueOf(tenantId));
            return new HarnessException(ErrorCode.NOT_FOUND, "A2A 任务不存在或当前租户不可见: " + taskId, details);
        });
    }

    public List<A2ATask> chainTasks(String tenantId, String chainId) {
        if (tenantId == null || chainId == null) {
            return List.of();
        }
        List<A2ATask> matched = new ArrayList<>();
        for (A2ATask task : tasks.values()) {
            if (tenantId.equals(task.tenantId()) && chainId.equals(task.chainId())) {
                matched.add(task);
            }
        }
        matched.sort(Comparator.comparingLong(A2ATask::createdAtMillis)
                .thenComparingInt(A2ATask::depth)
                .thenComparing(A2ATask::taskId));
        return List.copyOf(matched);
    }

    public List<A2ATask> tasksForTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        List<A2ATask> matched = new ArrayList<>();
        for (A2ATask task : tasks.values()) {
            if (tenantId.equals(task.tenantId())) {
                matched.add(task);
            }
        }
        matched.sort(Comparator.comparingLong(A2ATask::createdAtMillis).thenComparing(A2ATask::taskId));
        return List.copyOf(matched);
    }

    /** 当前系统时间工具，便于测试与响应构造。 */
    public static String currentTraceOr(String traceId) {
        return traceId == null || traceId.isBlank() ? TraceContext.currentOrNew() : traceId;
    }
}
