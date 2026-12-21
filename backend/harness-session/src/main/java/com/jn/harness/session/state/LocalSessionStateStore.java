package com.jn.harness.session.state;

import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionState;
import com.jn.harness.session.model.SessionStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 本地会话状态持久化实现：内存并发安全保存，传入持久化目录时每次变更写入 JSON 快照，
 * 重建实例后恢复会话、执行、已完成命令游标与恢复事件（时间字段统一使用 ISO 字符串）。
 */
public class LocalSessionStateStore implements SessionStateStore {

    public static final String STATE_FILE = "session-state.json";

    /** 持久化快照 DTO（字段为字符串/基础类型，避免 JSON 序列化依赖日期模块）。 */
    public static final class StateSnapshot {
        public Map<String, SessionDto> sessions = new LinkedHashMap<>();
        public Map<String, ExecutionDto> executions = new LinkedHashMap<>();
        public List<String> completedCommands = new ArrayList<>();
        public List<RecoveryEventDto> recoveryEvents = new ArrayList<>();
    }

    public static final class SessionDto {
        public String sessionId;
        public String tenantId;
        public String userId;
        public String status;
        public String createdAt;
        public String lastActiveAt;
        public String updatedAt;
    }

    public static final class ExecutionDto {
        public String executionId;
        public String sessionId;
        public String tenantId;
        public String userId;
        public String agentId;
        public String input;
        public String traceId;
        public String status;
        public int attempts;
        public String createdAt;
        public String startedAt;
        public String finishedAt;
        public String lastHeartbeatAt;
    }

    public static final class RecoveryEventDto {
        public String sessionId;
        public String executionId;
        public String type;
        public String reason;
        public List<String> requeuedCommandIds = new ArrayList<>();
        public String timestamp;
    }

    private final Path stateFile;
    private final Map<String, SessionState> sessions = new ConcurrentHashMap<>();
    private final Map<String, ExecutionState> executions = new ConcurrentHashMap<>();
    private final List<String> completedCommands = new CopyOnWriteArrayList<>();
    private final List<RecoveryEvent> recoveryEvents = new CopyOnWriteArrayList<>();

    public LocalSessionStateStore() {
        this(null);
    }

    public LocalSessionStateStore(Path baseDir) {
        if (baseDir == null) {
            this.stateFile = null;
        } else {
            try {
                Files.createDirectories(baseDir);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.stateFile = baseDir.resolve(STATE_FILE);
            load();
        }
    }

    @Override
    public Optional<SessionState> findSession(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    @Override
    public synchronized void saveSession(SessionState state) {
        sessions.put(state.sessionId(), state);
        persist();
    }

    @Override
    public List<SessionState> listSessions() {
        return List.copyOf(sessions.values());
    }

    @Override
    public Optional<ExecutionState> findExecution(String executionId) {
        return Optional.ofNullable(executions.get(executionId));
    }

    @Override
    public synchronized void saveExecution(ExecutionState state) {
        executions.put(state.executionId(), state);
        persist();
    }

    @Override
    public List<ExecutionState> listExecutions() {
        return List.copyOf(executions.values());
    }

    @Override
    public boolean isCommandCompleted(String commandId) {
        return completedCommands.contains(commandId);
    }

    @Override
    public synchronized void markCommandCompleted(String commandId) {
        if (commandId != null && !completedCommands.contains(commandId)) {
            completedCommands.add(commandId);
            persist();
        }
    }

    @Override
    public synchronized void appendRecoveryEvent(RecoveryEvent event) {
        recoveryEvents.add(event);
        persist();
    }

    @Override
    public List<RecoveryEvent> recoveryEvents() {
        return List.copyOf(recoveryEvents);
    }

    @Override
    public List<RecoveryEvent> recoveryEventsForSession(String sessionId) {
        return recoveryEvents.stream().filter(e -> sessionId != null && sessionId.equals(e.sessionId())).toList();
    }

    // ------------------------------------------------------------------ 持久化

    private void load() {
        if (stateFile == null || !Files.exists(stateFile)) {
            return;
        }
        try {
            String json = Files.readString(stateFile, StandardCharsets.UTF_8);
            StateSnapshot snapshot = JsonUtils.fromJson(json, StateSnapshot.class);
            if (snapshot == null) {
                return;
            }
            if (snapshot.sessions != null) {
                snapshot.sessions.values().forEach(dto -> {
                    SessionState state = toSessionState(dto);
                    sessions.put(state.sessionId(), state);
                });
            }
            if (snapshot.executions != null) {
                snapshot.executions.values().forEach(dto -> {
                    ExecutionState state = toExecutionState(dto);
                    executions.put(state.executionId(), state);
                });
            }
            if (snapshot.completedCommands != null) {
                completedCommands.clear();
                completedCommands.addAll(snapshot.completedCommands);
            }
            if (snapshot.recoveryEvents != null) {
                recoveryEvents.clear();
                snapshot.recoveryEvents.forEach(dto -> recoveryEvents.add(toRecoveryEvent(dto)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void persist() {
        if (stateFile == null) {
            return;
        }
        StateSnapshot snapshot = new StateSnapshot();
        sessions.values().forEach(state -> snapshot.sessions.put(state.sessionId(), toSessionDto(state)));
        executions.values().forEach(state -> snapshot.executions.put(state.executionId(), toExecutionDto(state)));
        snapshot.completedCommands.addAll(completedCommands);
        recoveryEvents.forEach(event -> snapshot.recoveryEvents.add(toRecoveryEventDto(event)));
        try {
            Files.writeString(stateFile, JsonUtils.toJson(snapshot), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static SessionDto toSessionDto(SessionState state) {
        SessionDto dto = new SessionDto();
        dto.sessionId = state.sessionId();
        dto.tenantId = state.tenantId();
        dto.userId = state.userId();
        dto.status = state.status().name();
        dto.createdAt = state.createdAt() == null ? null : state.createdAt().toString();
        dto.lastActiveAt = state.lastActiveAt() == null ? null : state.lastActiveAt().toString();
        dto.updatedAt = state.updatedAt() == null ? null : state.updatedAt().toString();
        return dto;
    }

    private static SessionState toSessionState(SessionDto dto) {
        return new SessionState(dto.sessionId, dto.tenantId, dto.userId, SessionStatus.valueOf(dto.status),
                parseInstant(dto.createdAt), parseInstant(dto.lastActiveAt), parseInstant(dto.updatedAt));
    }

    private static ExecutionDto toExecutionDto(ExecutionState state) {
        ExecutionDto dto = new ExecutionDto();
        dto.executionId = state.executionId();
        dto.sessionId = state.sessionId();
        dto.tenantId = state.tenantId();
        dto.userId = state.userId();
        dto.agentId = state.agentId();
        dto.input = state.input();
        dto.traceId = state.traceId();
        dto.status = state.status().name();
        dto.attempts = state.attempts();
        dto.createdAt = state.createdAt() == null ? null : state.createdAt().toString();
        dto.startedAt = state.startedAt() == null ? null : state.startedAt().toString();
        dto.finishedAt = state.finishedAt() == null ? null : state.finishedAt().toString();
        dto.lastHeartbeatAt = state.lastHeartbeatAt() == null ? null : state.lastHeartbeatAt().toString();
        return dto;
    }

    private static ExecutionState toExecutionState(ExecutionDto dto) {
        return new ExecutionState(dto.executionId, dto.sessionId, dto.tenantId, dto.userId, dto.agentId,
                dto.input, dto.traceId, ExecutionStatus.valueOf(dto.status), dto.attempts,
                parseInstant(dto.createdAt), parseInstant(dto.startedAt), parseInstant(dto.finishedAt),
                parseInstant(dto.lastHeartbeatAt));
    }

    private static RecoveryEventDto toRecoveryEventDto(RecoveryEvent event) {
        RecoveryEventDto dto = new RecoveryEventDto();
        dto.sessionId = event.sessionId();
        dto.executionId = event.executionId();
        dto.type = event.type();
        dto.reason = event.reason();
        dto.requeuedCommandIds = new ArrayList<>(event.requeuedCommandIds());
        dto.timestamp = event.timestamp() == null ? null : event.timestamp().toString();
        return dto;
    }

    private static RecoveryEvent toRecoveryEvent(RecoveryEventDto dto) {
        return new RecoveryEvent(dto.sessionId, dto.executionId, dto.type, dto.reason,
                dto.requeuedCommandIds == null ? List.of() : dto.requeuedCommandIds,
                parseInstant(dto.timestamp));
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
