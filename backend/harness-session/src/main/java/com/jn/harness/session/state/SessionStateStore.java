package com.jn.harness.session.state;

import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionState;

import java.util.List;
import java.util.Optional;

/** 会话与执行状态持久化端口，以及已完成命令游标与恢复事件存储。 */
public interface SessionStateStore {

    Optional<SessionState> findSession(String sessionId);

    void saveSession(SessionState state);

    List<SessionState> listSessions();

    Optional<ExecutionState> findExecution(String executionId);

    void saveExecution(ExecutionState state);

    List<ExecutionState> listExecutions();

    boolean isCommandCompleted(String commandId);

    void markCommandCompleted(String commandId);

    void appendRecoveryEvent(RecoveryEvent event);

    List<RecoveryEvent> recoveryEvents();

    List<RecoveryEvent> recoveryEventsForSession(String sessionId);
}
