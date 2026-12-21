package com.jn.harness.session.state;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.SessionStatus;

import java.util.Map;

/**
 * 会话与执行双状态机：集中校验合法迁移，非法迁移抛出结构化异常且不改变原状态。
 * 会话：NOT_EXISTS → ACTIVE；ACTIVE → COMPLETED / EXPIRED / CLOSED。
 * 执行：DISPATCHING → RUNNING / IDLE；RUNNING → IDLE；IDLE → DISPATCHING（重入队重试）。
 */
public final class SessionStateMachine {

    private SessionStateMachine() {
    }

    /** 校验会话是否可接受新命令：终态拒绝并返回对应错误码。 */
    public static void requireCanAcceptCommand(SessionStatus status, String sessionId) {
        SessionStatus effective = status == null ? SessionStatus.NOT_EXISTS : status;
        if (effective == SessionStatus.ACTIVE || effective == SessionStatus.NOT_EXISTS) {
            return;
        }
        if (effective == SessionStatus.EXPIRED) {
            throw new HarnessException(ErrorCode.SESSION_EXPIRED, "会话已过期，不再接受新命令",
                    Map.<String, Object>of("sessionId", sessionId, "status", effective.name()));
        }
        throw new HarnessException(ErrorCode.SESSION_FINISHED, "会话已结束，不再接受新命令",
                Map.<String, Object>of("sessionId", sessionId, "status", effective.name()));
    }

    /** 校验并返回会话迁移目标状态。from 为 null 视为 NOT_EXISTS。 */
    public static SessionStatus transitionSession(SessionStatus from, SessionStatus to, String sessionId) {
        if (to == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话目标状态不能为空",
                    Map.<String, Object>of("field", "to", "sessionId", sessionId));
        }
        SessionStatus source = from == null ? SessionStatus.NOT_EXISTS : from;
        boolean allowed = switch (source) {
            case NOT_EXISTS -> to == SessionStatus.ACTIVE;
            case ACTIVE -> to == SessionStatus.COMPLETED || to == SessionStatus.EXPIRED || to == SessionStatus.CLOSED;
            case COMPLETED, EXPIRED, CLOSED -> false;
        };
        if (!allowed) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "非法会话状态迁移: " + source + " -> " + to,
                    Map.<String, Object>of("sessionId", sessionId, "from", source.name(), "to", to.name()));
        }
        return to;
    }

    /** 校验并返回执行迁移目标状态。from 为 null 视为首次派发。 */
    public static ExecutionStatus transitionExecution(ExecutionStatus from, ExecutionStatus to, String executionId) {
        if (to == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行目标状态不能为空",
                    Map.<String, Object>of("field", "to", "executionId", executionId));
        }
        boolean allowed;
        if (from == null) {
            allowed = to == ExecutionStatus.DISPATCHING;
        } else {
            allowed = switch (from) {
                case DISPATCHING -> to == ExecutionStatus.RUNNING || to == ExecutionStatus.IDLE;
                case RUNNING -> to == ExecutionStatus.IDLE;
                case IDLE -> to == ExecutionStatus.DISPATCHING;
            };
        }
        if (!allowed) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "非法执行状态迁移: " + (from == null ? "NEW" : from) + " -> " + to,
                    Map.<String, Object>of("executionId", executionId,
                            "from", from == null ? "NEW" : from.name(), "to", to.name()));
        }
        return to;
    }
}
