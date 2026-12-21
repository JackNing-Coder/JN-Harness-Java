package com.jn.harness.protocol.agui;

import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.CancelSignal;
import com.jn.harness.agent.middleware.ToolApprovalDecision;
import com.jn.harness.agent.middleware.ToolApprovalInterceptor;
import com.jn.harness.agent.middleware.ToolApprovalRequest;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.governance.approval.ApprovalService;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * AG-UI 双向事件桥：上行接收工作台命令（审核确认/拒绝/中断）并影响执行流程，
 * 下行把执行进度、审核节点与最终结果映射为 AG-UI 事件推送。
 * 作为工具审批拦截器接入治理中间件：工具判定需人工审批时发布 approval.waiting 事件并阻塞等待，
 * 收到确认后批准审批任务并唤醒中间件重入网关执行真实工具；拒绝/中断/超时返回对应失败决策。
 */
public class AgUiBridge implements ToolApprovalInterceptor {

    private final ExecutionEventStream events;
    private final ApprovalService approvals;
    private final ProtocolTimeoutConfig config;
    private final AgUiEventMapper mapper = new AgUiEventMapper();
    private final AgUiCommandParser commandParser = new AgUiCommandParser();
    private final Map<String, RunChannel> channels = new ConcurrentHashMap<>();
    private final Map<String, Gate> gatesByTaskId = new ConcurrentHashMap<>();
    private final Map<String, Set<Gate>> gatesByExecution = new ConcurrentHashMap<>();
    private final Map<String, CancelSignal> cancelSignals = new ConcurrentHashMap<>();
    private final AtomicLong commandSequence = new AtomicLong();

    public AgUiBridge(ExecutionEventStream events, ApprovalService approvals) {
        this(events, approvals, ProtocolTimeoutConfig.defaults());
    }

    public AgUiBridge(ExecutionEventStream events, ApprovalService approvals, ProtocolTimeoutConfig config) {
        if (events == null || approvals == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 事件桥缺少事件流或审批服务");
        }
        this.events = events;
        this.approvals = approvals;
        this.config = config == null ? ProtocolTimeoutConfig.defaults() : config;
    }

    public AgUiBridge(ExecutionEventStream events, GovernanceFacade governance, ProtocolTimeoutConfig config) {
        this(events, governance == null ? null : governance.approvals(), config);
    }

    public ProtocolTimeoutConfig config() {
        return config;
    }

    public AgUiEventMapper mapper() {
        return mapper;
    }

    public AgUiCommandParser commandParser() {
        return commandParser;
    }

    /** 预挂载执行频道：在任务执行前调用可确保事件从第一条开始被缓冲。 */
    public void prepare(String executionId) {
        channel(executionId).ensureAttached();
    }

    /** 订阅指定执行的 AG-UI 事件：先回放已有历史事件，再推送后续实时事件。 */
    public AutoCloseable subscribe(String executionId, Consumer<AgUiEvent> listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 订阅缺少执行标识");
        }
        if (listener == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 订阅缺少事件回调");
        }
        return channel(executionId).subscribe(0L, listener);
    }

    /** 返回指定执行已产生的 AG-UI 事件历史（按序号顺序）。 */
    public List<AgUiEvent> history(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return List.of();
        }
        List<AgUiEvent> result = new ArrayList<>();
        for (AgentEvent event : events.history(executionId)) {
            AgUiEvent mapped = mapper.toAgUiEvent(event);
            if (mapped != null) {
                result.add(mapped);
            }
        }
        return List.copyOf(result);
    }

    public int activeSubscriberCount() {
        int count = 0;
        for (RunChannel channel : channels.values()) {
            count += channel.subscriberCount();
        }
        return count;
    }

    /** 返回已创建 RunChannel 的 executionId 只读快照，供协议运行列表查询。 */
    public Set<String> executionIds() {
        return Set.copyOf(channels.keySet());
    }

    /** 注册执行的取消信号，供工作台 INTERRUPT 命令中断正在进行或等待的工具调用。 */
    public void registerCancelSignal(String executionId, CancelSignal signal) {
        if (executionId == null || executionId.isBlank() || signal == null) {
            return;
        }
        cancelSignals.put(executionId, signal);
    }

    public void unregisterCancelSignal(String executionId, CancelSignal signal) {
        if (executionId == null || executionId.isBlank()) {
            return;
        }
        if (signal == null) {
            cancelSignals.remove(executionId);
        } else {
            cancelSignals.remove(executionId, signal);
        }
    }

    /** 当前执行是否有待处理的人工审批节点。 */
    public boolean hasPendingApproval(String executionId) {
        Set<Gate> gates = executionId == null ? null : gatesByExecution.get(executionId);
        if (gates == null) {
            return false;
        }
        for (Gate gate : gates) {
            if (!gate.isResolved()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ToolApprovalDecision onApprovalRequired(ToolApprovalRequest request) {
        if (request == null || request.executionId() == null || request.executionId().isBlank()
                || request.approvalTaskId() == null || request.approvalTaskId().isBlank()) {
            return null;
        }
        String executionId = request.executionId();
        String taskId = request.approvalTaskId();
        String sessionId = request.state() == null ? null : request.state().executionContext().sessionId();
        String traceId = request.state() == null ? null : request.state().executionContext().traceId();
        Gate gate = new Gate(executionId, taskId, request.call().callId(), request.call().toolId(),
                request.riskLevel(), request.tenantId(), request.agentId(), sessionId, traceId);
        gatesByTaskId.put(taskId, gate);
        gatesByExecution.computeIfAbsent(executionId, key -> ConcurrentHashMap.newKeySet()).add(gate);

        Map<String, Object> waitingPayload = new LinkedHashMap<>();
        waitingPayload.put("callId", request.call().callId());
        waitingPayload.put("toolId", request.call().toolId());
        waitingPayload.put("approvalTaskId", taskId);
        waitingPayload.put("status", "WAITING_APPROVAL");
        if (request.riskLevel() != null) {
            waitingPayload.put("riskLevel", request.riskLevel());
        }
        if (request.reason() != null) {
            waitingPayload.put("reason", request.reason());
        }
        publish(gate, AgentEventType.APPROVAL_WAITING, waitingPayload);

        try {
            long waitMillis = config.approvalWaitTimeout().toMillis();
            ToolApprovalDecision decision = gate.await(waitMillis);
            if (decision == null) {
                ToolApprovalDecision timeout = ToolApprovalDecision.timeout(
                        "人工审批等待超时(" + waitMillis + "ms)");
                safeReject(taskId, "system-timeout");
                if (gate.resolve(timeout, null, timeout.reason())) {
                    return timeout;
                }
                ToolApprovalDecision finalDecision = gate.decision();
                return finalDecision == null ? timeout : finalDecision;
            }
            return decision;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            ToolApprovalDecision interrupted = ToolApprovalDecision.interrupted("等待人工审批时线程被中断");
            safeReject(taskId, "system-interrupt");
            gate.resolve(interrupted, null, interrupted.reason());
            return interrupted;
        } finally {
            gatesByTaskId.remove(taskId);
            Set<Gate> gates = gatesByExecution.get(executionId);
            if (gates != null) {
                gates.remove(gate);
            }
        }
    }

    /** 处理工作台上行命令：确认/拒绝/中断审核节点并影响执行流程。 */
    public AgUiCommandResult handleCommand(String executionId, AgUiCommand command) {
        if (command == null) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令不能为空");
        }
        String effectiveExecution = command.executionId() == null ? executionId : command.executionId();
        if (effectiveExecution == null || effectiveExecution.isBlank()) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令缺少执行标识");
        }
        if (executionId != null && !executionId.isBlank() && command.executionId() != null
                && !executionId.equals(command.executionId())) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令执行标识与路径不一致",
                    Map.of("executionId", executionId, "commandExecutionId", command.executionId()));
        }
        String commandId = command.commandId() == null || command.commandId().isBlank()
                ? "cmd-" + commandSequence.incrementAndGet() : command.commandId();
        return switch (command.type()) {
            case CONFIRM_APPROVAL -> handleConfirm(effectiveExecution, command, commandId);
            case REJECT_APPROVAL -> handleReject(effectiveExecution, command, commandId);
            case INTERRUPT -> handleInterrupt(effectiveExecution, command, commandId);
        };
    }

    private AgUiCommandResult handleConfirm(String executionId, AgUiCommand command, String commandId) {
        Gate gate = requireGate(executionId, command.approvalTaskId());
        requirePending(gate);
        String approver = defaultApprover(command.approver());
        try {
            approvals.approve(gate.taskId, approver);
        } catch (HarnessException ex) {
            if (ex.errorCode() == ErrorCode.APPROVAL_TIMEOUT) {
                ToolApprovalDecision timeout = ToolApprovalDecision.timeout("审批任务已超时");
                gate.resolve(timeout, null, timeout.reason());
                return AgUiCommandResult.rejected(commandId, AgUiCommandType.CONFIRM_APPROVAL,
                        executionId, gate.taskId, "TIMEOUT", "审批任务已超时，调用已终止");
            }
            throw ex;
        }
        ToolApprovalDecision decision = ToolApprovalDecision.approved(approver);
        if (!gate.resolve(decision, approver, command.reason() == null ? "人工审批通过" : command.reason())) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "审批节点已被其他操作处理",
                    Map.of("approvalTaskId", gate.taskId, "executionId", executionId));
        }
        return AgUiCommandResult.accepted(commandId, AgUiCommandType.CONFIRM_APPROVAL, executionId,
                gate.taskId, "APPROVED", "审批确认已生效，流程恢复执行");
    }

    private AgUiCommandResult handleReject(String executionId, AgUiCommand command, String commandId) {
        Gate gate = requireGate(executionId, command.approvalTaskId());
        requirePending(gate);
        String approver = defaultApprover(command.approver());
        try {
            approvals.reject(gate.taskId, approver);
        } catch (HarnessException ex) {
            ApprovalStatus status = approvals.effectiveStatus(gate.taskId);
            if (status == ApprovalStatus.TIMED_OUT) {
                ToolApprovalDecision timeout = ToolApprovalDecision.timeout("审批任务已超时");
                gate.resolve(timeout, null, timeout.reason());
                return AgUiCommandResult.rejected(commandId, AgUiCommandType.REJECT_APPROVAL,
                        executionId, gate.taskId, "TIMEOUT", "审批任务已超时，调用已终止");
            }
            throw ex;
        }
        String reason = command.reason() == null ? "人工审批被拒绝" : command.reason();
        ToolApprovalDecision decision = ToolApprovalDecision.rejected(approver, reason);
        if (!gate.resolve(decision, approver, reason)) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "审批节点已被其他操作处理",
                    Map.of("approvalTaskId", gate.taskId, "executionId", executionId));
        }
        return AgUiCommandResult.accepted(commandId, AgUiCommandType.REJECT_APPROVAL, executionId,
                gate.taskId, "REJECTED", "审批已拒绝，调用已终止");
    }

    private AgUiCommandResult handleInterrupt(String executionId, AgUiCommand command, String commandId) {
        String approver = defaultApprover(command.approver());
        CancelSignal signal = cancelSignals.get(executionId);
        Set<Gate> pending = gatesByExecution.get(executionId);
        boolean known = channels.containsKey(executionId) || signal != null
                || (pending != null && !pending.isEmpty());
        if (!known) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "AG-UI 执行不存在或未激活: " + executionId,
                    Map.of("executionId", executionId));
        }
        if (signal != null) {
            signal.cancel();
        }
        String reason = command.reason() == null ? "工作台人工中断" : command.reason();
        int interrupted = 0;
        String lastTaskId = command.approvalTaskId();
        boolean matchedTaskId = command.approvalTaskId() == null;
        if (pending != null) {
            for (Gate gate : List.copyOf(pending)) {
                if (command.approvalTaskId() != null && !command.approvalTaskId().equals(gate.taskId)) {
                    continue;
                }
                matchedTaskId = true;
                ToolApprovalDecision decision = ToolApprovalDecision.interrupted(reason);
                if (!gate.isResolved()) {
                    safeReject(gate.taskId, approver);
                    if (gate.resolve(decision, approver, reason)) {
                        interrupted++;
                        lastTaskId = gate.taskId;
                    }
                }
            }
        }
        if (!matchedTaskId) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "指定审批任务不在当前执行的待审批节点中: "
                    + command.approvalTaskId(),
                    Map.of("executionId", executionId, "approvalTaskId", command.approvalTaskId()));
        }
        String message = interrupted > 0
                ? "已中断执行并终止 " + interrupted + " 个待审批调用"
                : "已发送执行中断信号";
        return AgUiCommandResult.accepted(commandId, AgUiCommandType.INTERRUPT, executionId,
                lastTaskId, "INTERRUPTED", message);
    }

    private Gate requireGate(String executionId, String approvalTaskId) {
        if (approvalTaskId != null) {
            Gate gate = gatesByTaskId.get(approvalTaskId);
            if (gate == null || gate.isResolved()) {
                throw new HarnessException(ErrorCode.NOT_FOUND, "审批节点不存在或已结束: " + approvalTaskId,
                        Map.of("executionId", executionId, "approvalTaskId", approvalTaskId));
            }
            if (!gate.executionId.equals(executionId)) {
                throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "审批节点不属于当前执行",
                        Map.of("executionId", executionId, "approvalTaskId", approvalTaskId));
            }
            return gate;
        }
        Set<Gate> gates = gatesByExecution.get(executionId);
        if (gates != null) {
            for (Gate gate : gates) {
                if (!gate.isResolved()) {
                    return gate;
                }
            }
        }
        throw new HarnessException(ErrorCode.NOT_FOUND, "当前执行没有待处理的审批节点",
                Map.of("executionId", executionId));
    }

    private static void requirePending(Gate gate) {
        if (gate.isResolved()) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "审批节点已处理: " + gate.taskId,
                    Map.of("approvalTaskId", gate.taskId, "executionId", gate.executionId));
        }
    }

    private static String defaultApprover(String approver) {
        return approver == null || approver.isBlank() ? "agui-operator" : approver;
    }

    private void safeReject(String taskId, String actor) {
        try {
            if (approvals.effectiveStatus(taskId) == ApprovalStatus.PENDING) {
                approvals.reject(taskId, actor == null || actor.isBlank() ? "system" : actor);
            }
        } catch (RuntimeException ignored) {
            // 审批任务状态收敛失败不影响协议层决策返回
        }
    }

    private void publish(Gate gate, AgentEventType type, Map<String, Object> payload) {
        channel(gate.executionId).ensureAttached();
        AgentEvent.Builder builder = AgentEvent.builder()
                .executionId(gate.executionId)
                .type(type)
                .payload(payload);
        if (gate.sessionId != null) {
            builder.sessionId(gate.sessionId);
        }
        if (gate.tenantId != null) {
            builder.tenantId(gate.tenantId);
        }
        if (gate.agentId != null) {
            builder.agentId(gate.agentId);
        }
        if (gate.traceId != null) {
            builder.traceId(gate.traceId);
        }
        events.publish(builder.build());
    }

    private RunChannel channel(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "AG-UI 事件频道缺少执行标识");
        }
        return channels.computeIfAbsent(executionId, RunChannel::new);
    }

    private final class Gate {
        private final String executionId;
        private final String taskId;
        private final String callId;
        private final String toolId;
        private final String riskLevel;
        private final String tenantId;
        private final String agentId;
        private final String sessionId;
        private final String traceId;
        private final CompletableFuture<ToolApprovalDecision> future = new CompletableFuture<>();
        private final AtomicBoolean resolved = new AtomicBoolean(false);
        private volatile ToolApprovalDecision decision;

        private Gate(String executionId, String taskId, String callId, String toolId, String riskLevel,
                     String tenantId, String agentId, String sessionId, String traceId) {
            this.executionId = executionId;
            this.taskId = taskId;
            this.callId = callId;
            this.toolId = toolId;
            this.riskLevel = riskLevel;
            this.tenantId = tenantId;
            this.agentId = agentId;
            this.sessionId = sessionId;
            this.traceId = traceId;
        }

        private boolean isResolved() {
            return resolved.get();
        }

        private ToolApprovalDecision decision() {
            return decision;
        }

        private ToolApprovalDecision await(long timeoutMillis) throws InterruptedException {
            try {
                return future.get(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
            } catch (TimeoutException ex) {
                return null;
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause();
                return ToolApprovalDecision.timeout("审批等待异常: "
                        + (cause == null ? "unknown" : String.valueOf(cause.getMessage())));
            }
        }

        private boolean resolve(ToolApprovalDecision approvalDecision, String approver, String reason) {
            if (approvalDecision == null || !resolved.compareAndSet(false, true)) {
                return false;
            }
            this.decision = approvalDecision;
            future.complete(approvalDecision);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("approvalTaskId", taskId);
            payload.put("callId", callId);
            payload.put("toolId", toolId);
            payload.put("status", approvalDecision.action().name());
            if (approver != null && !approver.isBlank()) {
                payload.put("approver", approver);
            }
            if (reason != null && !reason.isBlank()) {
                payload.put("reason", reason);
            }
            publish(this, AgentEventType.APPROVAL_RESOLVED, payload);
            return true;
        }
    }

    private final class RunChannel {

        private final String executionId;
        private final TreeMap<Long, AgUiEvent> buffer = new TreeMap<>();
        private final List<Subscription> subscribers = new ArrayList<>();
        private AutoCloseable liveHandle;
        private boolean attached;

        private RunChannel(String executionId) {
            this.executionId = executionId;
        }

        private synchronized void ensureAttached() {
            if (attached) {
                return;
            }
            attached = true;
            liveHandle = events.subscribe(executionId, this::onSourceEvent);
            for (AgentEvent event : events.history(executionId)) {
                AgUiEvent mapped = mapper.toAgUiEvent(event);
                if (mapped != null) {
                    buffer.putIfAbsent(mapped.seq(), mapped);
                }
            }
        }

        private synchronized AutoCloseable subscribe(long afterSeq, Consumer<AgUiEvent> listener) {
            ensureAttached();
            Subscription subscription = new Subscription(listener, afterSeq);
            for (AgUiEvent event : buffer.tailMap(afterSeq, false).values()) {
                if (event.seq() > subscription.cursor) {
                    subscription.cursor = event.seq();
                    deliver(subscription, event);
                }
            }
            subscribers.add(subscription);
            return () -> unsubscribe(subscription);
        }

        private synchronized void onSourceEvent(AgentEvent agentEvent) {
            AgUiEvent event = mapper.toAgUiEvent(agentEvent);
            if (event == null || buffer.containsKey(event.seq())) {
                return;
            }
            buffer.put(event.seq(), event);
            for (Subscription subscription : subscribers) {
                if (!subscription.active || event.seq() <= subscription.cursor) {
                    continue;
                }
                subscription.cursor = event.seq();
                deliver(subscription, event);
            }
        }

        private void deliver(Subscription subscription, AgUiEvent event) {
            try {
                subscription.listener.accept(event);
            } catch (RuntimeException ignored) {
                // 单个订阅者异常不影响其他连接与事件分发
            }
        }

        private synchronized void unsubscribe(Subscription subscription) {
            subscription.active = false;
            subscribers.remove(subscription);
        }

        private synchronized int subscriberCount() {
            int count = 0;
            for (Subscription subscription : subscribers) {
                if (subscription.active) {
                    count++;
                }
            }
            return count;
        }
    }

    private static final class Subscription {
        private final Consumer<AgUiEvent> listener;
        private long cursor;
        private boolean active = true;

        private Subscription(Consumer<AgUiEvent> listener, long cursor) {
            this.listener = listener;
            this.cursor = cursor;
        }
    }
}
