package com.jn.harness.app.console.journal;

import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.SessionStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话调度控制台日志：按会话记录控制台观测或驱动的会话/执行状态流转与命令提交/完成状态，
 * 内存保存、线程安全、每会话有界；与 SessionRegistry 当前快照及 SessionCommandQueue 队列/租约
 * 合并输出，解决队列瞬时清空后无法观察命令结果的展示问题。
 */
@Component
public class ConsoleSessionJournal {

    public static final int MAX_TRANSITIONS_PER_SESSION = 200;
    public static final int MAX_COMMANDS_PER_SESSION = 100;

    public static final String KIND_SESSION = "SESSION";
    public static final String KIND_EXECUTION = "EXECUTION";
    public static final String COMMAND_STATUS_SUBMITTED = "SUBMITTED";

    private final ConcurrentHashMap<String, SessionLog> logs = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ 会话与执行状态流转

    /** 记录会话状态变化：from 可为空（未知来源），to 为目标状态。 */
    public TransitionRecord recordSessionTransition(String tenantId, String sessionId, SessionStatus from,
                                                    SessionStatus to, String reason, String trigger) {
        return recordTransition(new TransitionRecord(sessionId, tenantId, KIND_SESSION, null,
                from == null ? null : from.name(), to == null ? null : to.name(), reason, trigger, Instant.now()));
    }

    /** 记录执行状态变化：executionId 为关联执行标识。 */
    public TransitionRecord recordExecutionTransition(String tenantId, String sessionId, String executionId,
                                                      ExecutionStatus from, ExecutionStatus to, String reason,
                                                      String trigger) {
        return recordTransition(new TransitionRecord(sessionId, tenantId, KIND_EXECUTION, executionId,
                from == null ? null : from.name(), to == null ? null : to.name(), reason, trigger, Instant.now()));
    }

    private TransitionRecord recordTransition(TransitionRecord record) {
        if (record.sessionId() == null || record.sessionId().isBlank()) {
            throw new IllegalArgumentException("会话流转记录缺少会话标识");
        }
        SessionLog log = logs.computeIfAbsent(record.sessionId(), key -> new SessionLog());
        synchronized (log) {
            log.transitions.addLast(record);
            while (log.transitions.size() > MAX_TRANSITIONS_PER_SESSION) {
                log.transitions.removeFirst();
            }
        }
        return record;
    }

    // ------------------------------------------------------------------ 命令提交与完成

    /** 记录命令提交：初始状态 SUBMITTED，执行标识与命令标识一致。 */
    public CommandRecord recordCommandSubmitted(String tenantId, String sessionId, String commandId,
                                                String userId, String agentId, String input, String traceId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("命令日志缺少会话标识");
        }
        CommandRecord record = new CommandRecord(tenantId, sessionId, commandId, commandId, userId, agentId,
                input, traceId, COMMAND_STATUS_SUBMITTED, null, null, null, 0, Instant.now(), null, null);
        SessionLog log = logs.computeIfAbsent(sessionId, key -> new SessionLog());
        synchronized (log) {
            log.putCommand(record);
        }
        return record;
    }

    /** 记录命令执行结果：把已提交命令更新为 COMPLETED 或 FAILED 并保留结论或错误信息。 */
    public CommandRecord recordCommandCompleted(CommandExecutionResult result) {
        if (result == null || result.sessionId() == null || result.sessionId().isBlank()) {
            throw new IllegalArgumentException("命令执行结果缺少会话标识");
        }
        SessionLog log = logs.computeIfAbsent(result.sessionId(), key -> new SessionLog());
        synchronized (log) {
            CommandRecord existing = log.commands.get(result.commandId());
            CommandRecord updated;
            if (existing == null) {
                Instant submittedAt = result.startedAt() == null ? result.finishedAt() : result.startedAt();
                updated = new CommandRecord(result.tenantId(), result.sessionId(), result.commandId(),
                        result.commandId(), null, null, null, null,
                        result.status() == null ? CommandStatus.FAILED.name() : result.status().name(),
                        result.output(), result.errorCode(), result.errorMessage(), result.attempts(),
                        submittedAt, result.startedAt(), result.finishedAt());
            } else {
                updated = existing.completed(result);
            }
            log.putCommand(updated);
            return updated;
        }
    }

    /** 记录命令异步异常：无命令结果对象时把命令标记为 FAILED 并保留错误码与错误信息。 */
    public CommandRecord recordCommandFailure(String tenantId, String sessionId, String commandId,
                                              String errorCode, String errorMessage) {
        SessionLog log = logs.computeIfAbsent(sessionId, key -> new SessionLog());
        synchronized (log) {
            CommandRecord existing = log.commands.get(commandId);
            CommandRecord updated = existing == null
                    ? new CommandRecord(tenantId, sessionId, commandId, commandId, null, null, null, null,
                            CommandStatus.FAILED.name(), null, errorCode, errorMessage, 0,
                            Instant.now(), null, Instant.now())
                    : existing.failed(errorCode, errorMessage, Instant.now());
            log.putCommand(updated);
            return updated;
        }
    }

    // ------------------------------------------------------------------ 查询

    /** 按会话列出会话与执行的状态流转记录（按记录顺序，最旧在前）。 */
    public List<TransitionRecord> transitionsForSession(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        SessionLog log = logs.get(sessionId);
        if (log == null) {
            return List.of();
        }
        synchronized (log) {
            return List.copyOf(new ArrayList<>(log.transitions));
        }
    }

    /** 按会话列出命令提交与完成记录（按提交顺序，最旧在前）。 */
    public List<CommandRecord> commandsForSession(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        SessionLog log = logs.get(sessionId);
        if (log == null) {
            return List.of();
        }
        synchronized (log) {
            return List.copyOf(log.commands.values());
        }
    }

    // ------------------------------------------------------------------ 内部结构

    private static final class SessionLog {
        private final Deque<TransitionRecord> transitions = new ArrayDeque<>();
        private final Map<String, CommandRecord> commands = new LinkedHashMap<>();

        private void putCommand(CommandRecord record) {
            if (!commands.containsKey(record.commandId()) && commands.size() >= MAX_COMMANDS_PER_SESSION) {
                Iterator<CommandRecord> iterator = commands.values().iterator();
                if (iterator.hasNext()) {
                    iterator.next();
                    iterator.remove();
                }
            }
            commands.put(record.commandId(), record);
        }
    }

    /** 会话或执行的状态流转记录：类型、会话、关联执行、前后状态、原因、触发方与时间。 */
    public record TransitionRecord(
            String sessionId,
            String tenantId,
            String kind,
            String executionId,
            String from,
            String to,
            String reason,
            String trigger,
            Instant at) {
    }

    /** 命令日志：提交与完成状态、结论或错误、尝试次数与各阶段时间。 */
    public record CommandRecord(
            String tenantId,
            String sessionId,
            String commandId,
            String executionId,
            String userId,
            String agentId,
            String input,
            String traceId,
            String status,
            String conclusion,
            String errorCode,
            String errorMessage,
            int attempts,
            Instant submittedAt,
            Instant startedAt,
            Instant finishedAt) {

        public CommandRecord completed(CommandExecutionResult result) {
            int resolvedAttempts = result.attempts() > 0 ? result.attempts() : attempts;
            return new CommandRecord(tenantId, sessionId, commandId, executionId, userId, agentId, input, traceId,
                    result.status() == null ? CommandStatus.FAILED.name() : result.status().name(),
                    result.output(), result.errorCode(), result.errorMessage(), resolvedAttempts, submittedAt,
                    result.startedAt() == null ? startedAt : result.startedAt(),
                    result.finishedAt() == null ? Instant.now() : result.finishedAt());
        }

        public CommandRecord failed(String errorCode, String errorMessage, Instant finishedAt) {
            return new CommandRecord(tenantId, sessionId, commandId, executionId, userId, agentId, input, traceId,
                    CommandStatus.FAILED.name(), conclusion, errorCode, errorMessage, attempts, submittedAt,
                    startedAt, finishedAt);
        }
    }
}
