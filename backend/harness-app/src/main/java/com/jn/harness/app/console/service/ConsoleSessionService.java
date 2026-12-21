package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.SessionCommandRecordDto;
import com.jn.harness.app.console.dto.SessionCommandSubmitRequest;
import com.jn.harness.app.console.dto.SessionCommandSubmittedDto;
import com.jn.harness.app.console.dto.SessionCreateRequest;
import com.jn.harness.app.console.dto.SessionDetailDto;
import com.jn.harness.app.console.dto.SessionExecutionDto;
import com.jn.harness.app.console.dto.SessionForceEndDto;
import com.jn.harness.app.console.dto.SessionForceEndRequest;
import com.jn.harness.app.console.dto.SessionHeartbeatLossDto;
import com.jn.harness.app.console.dto.SessionHeartbeatRequest;
import com.jn.harness.app.console.dto.SessionHistoryEntryDto;
import com.jn.harness.app.console.dto.SessionQueuedCommandDto;
import com.jn.harness.app.console.dto.SessionRecoverDto;
import com.jn.harness.app.console.dto.SessionRecoveryEventDto;
import com.jn.harness.app.console.dto.SessionSummaryDto;
import com.jn.harness.app.console.journal.ConsoleSessionJournal;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.SessionStateStore;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 会话调度控制台服务：列表与创建演示会话、提交命令并异步记录完成状态、聚合会话详情，
 * 以及心跳上报、心跳丢失模拟、恢复与强制结束。
 * 详情合并 SessionRegistry 当前快照、ConsoleSessionJournal 流转日志、SessionCommandQueue 队列与租约、
 * 关联执行及恢复事件；跨租户访问统一返回 404。
 */
@Service
public class ConsoleSessionService {

    private static final String DEFAULT_AGENT_ID = AgentCatalog.REPORT_GEN;
    private static final String TRIGGER_CREATE = "CONSOLE_CREATE";
    private static final String TRIGGER_COMMAND = "CONSOLE_COMMAND";
    private static final String TRIGGER_HEARTBEAT_LOSS = "HEARTBEAT_LOSS";
    private static final String TRIGGER_RECOVER = "CONSOLE_RECOVER";
    private static final String TRIGGER_FORCE_END = "CONSOLE_FORCE_END";
    private static final String TRIGGER_SNAPSHOT = "SNAPSHOT";
    private static final String KIND_SESSION = "SESSION";
    private static final String KIND_EXECUTION = "EXECUTION";
    private static final String KIND_COMMAND = "COMMAND";

    private final SessionRegistry registry;
    private final SessionScheduler scheduler;
    private final SessionCommandQueue queue;
    private final ConsoleSessionJournal journal;
    private final SessionStateStore stateStore;
    private final MetricsService metricsService;

    public ConsoleSessionService(SessionRegistry registry, SessionScheduler scheduler,
                                 SessionCommandQueue queue, ConsoleSessionJournal journal,
                                 SessionStateStore stateStore, MetricsService metricsService) {
        this.registry = registry;
        this.scheduler = scheduler;
        this.queue = queue;
        this.journal = journal;
        this.stateStore = stateStore;
        this.metricsService = metricsService;
    }

    // ------------------------------------------------------------------ 列表与详情

    public ConsoleListDto<SessionSummaryDto> list(ConsoleRequestContext context) {
        Map<String, List<ExecutionState>> executionsBySession = new HashMap<>();
        for (ExecutionState execution : registry.listExecutions()) {
            executionsBySession.computeIfAbsent(execution.sessionId(), key -> new ArrayList<>()).add(execution);
        }
        List<SessionSummaryDto> items = registry.listSessions().stream()
                .filter(state -> context.tenantId().equals(state.tenantId()))
                .sorted(Comparator
                        .comparing(SessionState::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(SessionState::sessionId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(state -> SessionSummaryDto.from(state, queue.size(state.sessionId()),
                        executionsBySession.getOrDefault(state.sessionId(), List.of())))
                .toList();
        return ConsoleListDto.of(items);
    }

    public SessionDetailDto detail(ConsoleRequestContext context, String sessionId) {
        return buildDetail(requireSession(context, sessionId));
    }

    // ------------------------------------------------------------------ 创建会话与提交命令

    public SessionDetailDto create(ConsoleRequestContext context, SessionCreateRequest request) {
        String sessionId = request == null ? null : blankToNull(request.sessionId());
        if (sessionId == null) {
            sessionId = "sess-" + UUID.randomUUID();
        }
        String userId = request == null ? null : blankToNull(request.userId());
        if (userId == null) {
            userId = context.userId();
        }
        String agentId = request == null ? null : blankToNull(request.agentId());
        if (agentId == null) {
            agentId = DEFAULT_AGENT_ID;
        }
        SessionStatus before = registry.statusOf(sessionId);
        SessionCommand command = new SessionCommand("create-" + UUID.randomUUID(), sessionId, context.tenantId(),
                userId, agentId, "console-session-create", context.traceId(), Instant.now(), 1);
        SessionState state = registry.activate(command);
        if (before != state.status()) {
            journal.recordSessionTransition(context.tenantId(), sessionId, before, state.status(),
                    "控制台创建会话", TRIGGER_CREATE);
        }
        return buildDetail(state);
    }

    public SessionCommandSubmittedDto submitCommand(ConsoleRequestContext context, String sessionId,
                                                    SessionCommandSubmitRequest request) {
        String id = requireText(sessionId, "sessionId", "会话标识不能为空");
        if (request == null) {
            throw validation("body", "命令请求不能为空");
        }
        String commandId = blankToNull(request.commandId());
        if (commandId == null) {
            commandId = "cmd-" + UUID.randomUUID();
        }
        final String resolvedCommandId = commandId;
        String userId = blankToNull(request.userId());
        if (userId == null) {
            userId = context.userId();
        }
        String agentId = blankToNull(request.agentId());
        SessionCommandRequest commandRequest = SessionCommandRequest.builder()
                .tenantId(context.tenantId())
                .userId(userId)
                .agentId(agentId == null ? DEFAULT_AGENT_ID : agentId)
                .sessionId(id)
                .commandId(resolvedCommandId)
                .input(request.input())
                .traceId(context.traceId())
                .build();
        SessionStatus before = registry.statusOf(id);
        CompletableFuture<CommandExecutionResult> future = scheduler.submit(commandRequest);
        SessionState state = registry.findSession(id).orElse(null);
        if (state != null && before != state.status()) {
            journal.recordSessionTransition(context.tenantId(), id, before, state.status(),
                    "提交命令激活会话", TRIGGER_COMMAND);
        }
        journal.recordCommandSubmitted(context.tenantId(), id, resolvedCommandId, commandRequest.userId(),
                commandRequest.agentId(), commandRequest.input(), context.traceId());
        future.whenComplete((result, error) -> {
            if (error != null) {
                String code = error instanceof HarnessException he
                        ? he.errorCode().name() : ErrorCode.INTERNAL_ERROR.name();
                String message = error.getMessage() == null ? "命令执行异常" : error.getMessage();
                journal.recordCommandFailure(context.tenantId(), id, resolvedCommandId, code, message);
            } else if (result != null) {
                journal.recordCommandCompleted(result);
            }
        });
        String status = ConsoleSessionJournal.COMMAND_STATUS_SUBMITTED;
        try {
            CommandExecutionResult immediate = future.getNow(null);
            if (immediate != null && immediate.status() != null) {
                status = immediate.status().name();
            }
        } catch (RuntimeException ignored) {
            // 未来异常完成时保持提交态，完成结果由 whenComplete 写入日志
        }
        return new SessionCommandSubmittedDto(resolvedCommandId, resolvedCommandId, id, status, context.traceId());
    }

    // ------------------------------------------------------------------ 心跳、心跳丢失模拟、恢复与强制结束

    public SessionExecutionDto heartbeat(ConsoleRequestContext context, String sessionId,
                                         SessionHeartbeatRequest request) {
        SessionState state = requireSession(context, sessionId);
        String requestedId = request == null ? null : blankToNull(request.executionId());
        ExecutionState target;
        if (requestedId != null) {
            target = requireExecution(context, state.sessionId(), requestedId);
        } else {
            target = findRunningExecution(state.sessionId());
            if (target == null) {
                throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION,
                        "会话内没有 RUNNING 执行可上报心跳",
                        Map.<String, Object>of("sessionId", state.sessionId()));
            }
        }
        return SessionExecutionDto.from(registry.heartbeat(target.executionId()));
    }

    public SessionHeartbeatLossDto simulateHeartbeatLoss(ConsoleRequestContext context, String sessionId) {
        SessionState state = requireSession(context, sessionId);
        String id = state.sessionId();
        ExecutionState running = findRunningExecution(id);
        boolean synthesized = false;
        if (running == null) {
            String executionId = "cmd-sim-" + UUID.randomUUID();
            SessionCommand command = new SessionCommand(executionId, id, state.tenantId(), context.userId(),
                    DEFAULT_AGENT_ID, "模拟心跳丢失执行", context.traceId(), Instant.now(), 1);
            registry.activate(command);
            ExecutionState prepared = registry.prepareExecution(command);
            journal.recordExecutionTransition(context.tenantId(), id, executionId, null, prepared.status(),
                    "合成心跳丢失演示执行", TRIGGER_HEARTBEAT_LOSS);
            ExecutionState started = registry.transitionExecution(executionId, ExecutionStatus.RUNNING);
            journal.recordExecutionTransition(context.tenantId(), id, executionId, prepared.status(),
                    started.status(), "合成心跳丢失演示执行", TRIGGER_HEARTBEAT_LOSS);
            running = started;
            synthesized = true;
        }
        String executionId = running.executionId();
        ExecutionStatus beforeStatus = running.status();
        String previousStatus = beforeStatus == null ? null : beforeStatus.name();
        stateStore.saveExecution(running.withHeartbeat(Instant.now().minus(Duration.ofHours(1))));
        List<RecoveryEvent> events = scheduler.detectStaleExecutions();
        RecoveryEvent matched = events.stream()
                .filter(event -> executionId.equals(event.executionId()))
                .findFirst()
                .orElse(null);
        if (matched == null) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "心跳丢失未产生恢复事件",
                    Map.<String, Object>of("sessionId", id, "executionId", executionId));
        }
        ExecutionState after = registry.findExecution(executionId).orElse(null);
        ExecutionStatus afterStatus = after == null ? null : after.status();
        String currentStatus = afterStatus == null ? null : afterStatus.name();
        if (beforeStatus != null && afterStatus != null && beforeStatus != afterStatus) {
            journal.recordExecutionTransition(context.tenantId(), id, executionId, beforeStatus, afterStatus,
                    matched.reason(), TRIGGER_HEARTBEAT_LOSS);
        }
        return new SessionHeartbeatLossDto(id, executionId, previousStatus, currentStatus, synthesized,
                SessionRecoveryEventDto.from(matched, previousStatus, currentStatus),
                after == null ? null : SessionExecutionDto.from(after));
    }

    public SessionRecoverDto recover(ConsoleRequestContext context, String sessionId) {
        SessionState state = requireSession(context, sessionId);
        String id = state.sessionId();
        SessionStatus beforeSessionStatus = state.status();
        Map<String, ExecutionStatus> beforeStatuses = new HashMap<>();
        for (ExecutionState execution : executionsForSession(id)) {
            beforeStatuses.put(execution.executionId(), execution.status());
        }
        List<RecoveryEvent> events = scheduler.recover();
        List<SessionRecoveryEventDto> eventDtos = new ArrayList<>();
        for (RecoveryEvent event : events) {
            if (!id.equals(event.sessionId())) {
                continue;
            }
            ExecutionStatus before = beforeStatuses.get(event.executionId());
            ExecutionState after = registry.findExecution(event.executionId()).orElse(null);
            ExecutionStatus current = after == null ? null : after.status();
            if (before != null && current != null && before != current) {
                journal.recordExecutionTransition(context.tenantId(), id, event.executionId(), before, current,
                        event.reason(), TRIGGER_RECOVER);
            }
            eventDtos.add(SessionRecoveryEventDto.from(event,
                    before == null ? null : before.name(), current == null ? null : current.name()));
        }
        SessionState afterSession = registry.findSession(id).orElse(state);
        if (beforeSessionStatus != null && beforeSessionStatus != afterSession.status()) {
            journal.recordSessionTransition(context.tenantId(), id, beforeSessionStatus, afterSession.status(),
                    "恢复流程会话状态迁移", TRIGGER_RECOVER);
        }
        return new SessionRecoverDto(id,
                afterSession.status() == null ? null : afterSession.status().name(),
                eventDtos.size(), eventDtos);
    }

    public SessionForceEndDto forceEnd(ConsoleRequestContext context, String sessionId,
                                       SessionForceEndRequest request) {
        SessionState state = requireSession(context, sessionId);
        String id = state.sessionId();
        String executionId = request == null ? null : blankToNull(request.executionId());
        String targetStatusText = request == null ? null : blankToNull(request.targetSessionStatus());
        String reason = request == null ? null : blankToNull(request.reason());
        if (executionId != null) {
            return forceEndExecution(context, state, requireExecution(context, id, executionId), reason);
        }
        if (targetStatusText != null) {
            SessionStatus target = parseSessionStatus(targetStatusText);
            return closeSession(context, state, target, reason == null ? "控制台强制结束会话" : reason);
        }
        ExecutionState active = executionsForSession(id).stream()
                .filter(execution -> execution.status() == ExecutionStatus.RUNNING
                        || execution.status() == ExecutionStatus.DISPATCHING)
                .reduce((first, second) -> second)
                .orElse(null);
        if (active != null) {
            return forceEndExecution(context, state, active, reason);
        }
        return closeSession(context, state, SessionStatus.CLOSED,
                reason == null ? "控制台强制结束会话" : reason);
    }

    // ------------------------------------------------------------------ 详情聚合

    private SessionDetailDto buildDetail(SessionState state) {
        String sessionId = state.sessionId();
        List<ConsoleSessionJournal.TransitionRecord> transitions = journal.transitionsForSession(sessionId);
        List<ConsoleSessionJournal.CommandRecord> commandRecords = journal.commandsForSession(sessionId);
        List<ExecutionState> executions = executionsForSession(sessionId);

        List<SessionHistoryEntryDto> history = new ArrayList<>();
        String lastSessionStatus = null;
        Map<String, String> lastExecutionStatus = new LinkedHashMap<>();
        for (ConsoleSessionJournal.TransitionRecord transition : transitions) {
            history.add(new SessionHistoryEntryDto(transition.kind(), sessionId, transition.executionId(), null,
                    transition.from(), transition.to(), transition.reason(), transition.trigger(),
                    transition.at()));
            if (KIND_SESSION.equals(transition.kind())) {
                lastSessionStatus = transition.to();
            } else if (KIND_EXECUTION.equals(transition.kind()) && transition.executionId() != null) {
                lastExecutionStatus.put(transition.executionId(), transition.to());
            }
        }
        if (lastSessionStatus == null || !lastSessionStatus.equals(state.status().name())) {
            history.add(new SessionHistoryEntryDto(KIND_SESSION, sessionId, null, null, lastSessionStatus,
                    state.status().name(), "当前会话状态快照", TRIGGER_SNAPSHOT,
                    firstInstant(state.updatedAt(), state.createdAt())));
        }
        for (ExecutionState execution : executions) {
            String current = execution.status() == null ? null : execution.status().name();
            String last = lastExecutionStatus.get(execution.executionId());
            if (last == null || !last.equals(current)) {
                history.add(new SessionHistoryEntryDto(KIND_EXECUTION, sessionId, execution.executionId(), null,
                        last, current, "当前执行状态快照", TRIGGER_SNAPSHOT,
                        firstInstant(execution.finishedAt(), execution.lastHeartbeatAt(),
                                execution.startedAt(), execution.createdAt())));
            }
        }
        List<SessionCommandRecordDto> commands = new ArrayList<>(commandRecords.size());
        for (ConsoleSessionJournal.CommandRecord record : commandRecords) {
            commands.add(SessionCommandRecordDto.from(record));
            history.add(new SessionHistoryEntryDto(KIND_COMMAND, sessionId, record.executionId(),
                    record.commandId(), null, ConsoleSessionJournal.COMMAND_STATUS_SUBMITTED, "命令提交",
                    TRIGGER_COMMAND, record.submittedAt()));
            if (!ConsoleSessionJournal.COMMAND_STATUS_SUBMITTED.equals(record.status())) {
                String reason = hasText(record.errorMessage()) ? record.errorMessage()
                        : ("COMPLETED".equals(record.status()) ? "命令执行完成" : "命令执行失败");
                history.add(new SessionHistoryEntryDto(KIND_COMMAND, sessionId, record.executionId(),
                        record.commandId(), ConsoleSessionJournal.COMMAND_STATUS_SUBMITTED, record.status(),
                        reason, TRIGGER_COMMAND, firstInstant(record.finishedAt(), record.submittedAt())));
            }
        }
        history.sort(Comparator.comparing(SessionHistoryEntryDto::at,
                Comparator.nullsLast(Comparator.naturalOrder())));

        List<SessionQueuedCommandDto> queueItems = queue.list(sessionId).stream()
                .map(SessionQueuedCommandDto::from)
                .toList();
        String leaseOwner = queue.leaseOwner(sessionId).orElse(null);
        List<SessionExecutionDto> executionDtos = executions.stream()
                .map(SessionExecutionDto::from)
                .toList();
        List<SessionRecoveryEventDto> recoveryEvents = registry.recoveryEventsForSession(sessionId).stream()
                .sorted(Comparator.comparing(RecoveryEvent::timestamp,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(event -> toRecoveryEventDto(event, transitions))
                .toList();
        return new SessionDetailDto(state.sessionId(), state.tenantId(), state.userId(),
                state.status() == null ? null : state.status().name(), state.createdAt(),
                state.lastActiveAt(), state.updatedAt(), history, queueItems, leaseOwner,
                executionDtos, commands, recoveryEvents);
    }

    // ------------------------------------------------------------------ 私有辅助

    private SessionState requireSession(ConsoleRequestContext context, String sessionId) {
        String id = requireText(sessionId, "sessionId", "会话标识不能为空");
        SessionState state = registry.findSession(id)
                .orElseThrow(() -> ConsoleRequestContext.notFound("会话", id));
        context.requireSameTenant(state.tenantId(), "会话", id);
        return state;
    }

    private ExecutionState requireExecution(ConsoleRequestContext context, String sessionId, String executionId) {
        ExecutionState execution = registry.findExecution(executionId)
                .orElseThrow(() -> ConsoleRequestContext.notFound("执行", executionId));
        if (!sessionId.equals(execution.sessionId())
                || execution.tenantId() == null
                || !context.tenantId().equals(execution.tenantId())) {
            throw ConsoleRequestContext.notFound("执行", executionId);
        }
        return execution;
    }

    private ExecutionState findRunningExecution(String sessionId) {
        return executionsForSession(sessionId).stream()
                .filter(execution -> execution.status() == ExecutionStatus.RUNNING)
                .findFirst()
                .orElse(null);
    }

    private List<ExecutionState> executionsForSession(String sessionId) {
        return registry.listExecutions().stream()
                .filter(execution -> sessionId.equals(execution.sessionId()))
                .sorted(Comparator
                        .comparing((ExecutionState execution) -> execution.createdAt() == null
                                ? Instant.EPOCH : execution.createdAt())
                        .thenComparing(execution -> execution.executionId() == null ? "" : execution.executionId()))
                .toList();
    }

    private SessionForceEndDto forceEndExecution(ConsoleRequestContext context, SessionState state,
                                                 ExecutionState execution, String reason) {
        String effectiveReason = reason == null ? "控制台强制结束执行" : reason;
        ExecutionStatus before = execution.status();
        ExecutionState updated = registry.forceEnd(execution.executionId(), effectiveReason);
        if (before != updated.status() && metricsService != null
                && state.tenantId() != null && !state.tenantId().isBlank()) {
            metricsService.recordHeartbeat(state.tenantId(), false, true);
        }
        if (before != updated.status()) {
            journal.recordExecutionTransition(context.tenantId(), state.sessionId(), execution.executionId(),
                    before, updated.status(), effectiveReason, TRIGGER_FORCE_END);
        }
        return new SessionForceEndDto(state.sessionId(),
                state.status() == null ? null : state.status().name(),
                SessionExecutionDto.from(updated), effectiveReason);
    }

    private SessionForceEndDto closeSession(ConsoleRequestContext context, SessionState state,
                                            SessionStatus target, String reason) {
        SessionStatus before = state.status();
        SessionState updated = registry.transitionSession(state.sessionId(), target);
        if (before != updated.status()) {
            journal.recordSessionTransition(context.tenantId(), state.sessionId(), before, updated.status(),
                    reason, TRIGGER_FORCE_END);
        }
        return new SessionForceEndDto(state.sessionId(),
                updated.status() == null ? null : updated.status().name(), null, reason);
    }

    private static SessionStatus parseSessionStatus(String value) {
        try {
            return SessionStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw validation("targetSessionStatus", "不支持的会话目标状态: " + value);
        }
    }

    private static SessionRecoveryEventDto toRecoveryEventDto(RecoveryEvent event,
                                                              List<ConsoleSessionJournal.TransitionRecord> transitions) {
        if (event == null) {
            return null;
        }
        String previousStatus = null;
        String currentStatus = null;
        String executionId = event.executionId();
        if (executionId != null) {
            Instant cutoff = event.timestamp() == null ? null : event.timestamp().plusSeconds(5);
            for (ConsoleSessionJournal.TransitionRecord transition : transitions) {
                if (!KIND_EXECUTION.equals(transition.kind())
                        || !executionId.equals(transition.executionId())) {
                    continue;
                }
                if (cutoff != null && transition.at() != null && transition.at().isAfter(cutoff)) {
                    continue;
                }
                previousStatus = transition.from();
                currentStatus = transition.to();
            }
        }
        return SessionRecoveryEventDto.from(event, previousStatus, currentStatus);
    }

    private static Instant firstInstant(Instant... candidates) {
        for (Instant candidate : candidates) {
            if (candidate != null) {
                return candidate;
            }
        }
        return Instant.now();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
