package com.jn.harness.protocol.agui;

import com.jn.harness.common.event.AgentEventType;

/** AG-UI 外部事件类型：与内部 AgentEventType 一一映射，用于工作台事件流推送。 */
public enum AgUiEventType {

    RUN_STARTED("run.started"),
    STEP_PLANNING("step.planning"),
    MODEL_REQUEST("model.request"),
    TEXT_MESSAGE_CONTENT("text.delta"),
    TOOL_CALL_START("tool.call"),
    TOOL_CALL_RESULT("tool.result"),
    EVIDENCE_REFERENCE("evidence.reference"),
    APPROVAL_WAITING("approval.waiting"),
    APPROVAL_RESOLVED("approval.resolved"),
    RUN_CONCLUSION("run.conclusion"),
    RUN_ERROR("run.error"),
    RUN_FINISHED("run.finished");

    private final String wireType;

    AgUiEventType(String wireType) {
        this.wireType = wireType;
    }

    public String wireType() {
        return wireType;
    }

    public boolean terminal() {
        return this == RUN_FINISHED || this == RUN_ERROR;
    }

    public static AgUiEventType fromInternal(AgentEventType internalType) {
        if (internalType == null) {
            return RUN_ERROR;
        }
        return switch (internalType) {
            case EXECUTION_STARTED -> RUN_STARTED;
            case PLANNING -> STEP_PLANNING;
            case MODEL_REQUEST -> MODEL_REQUEST;
            case MODEL_DELTA -> TEXT_MESSAGE_CONTENT;
            case TOOL_CALL -> TOOL_CALL_START;
            case TOOL_RESULT -> TOOL_CALL_RESULT;
            case EVIDENCE_REFERENCE -> EVIDENCE_REFERENCE;
            case APPROVAL_WAITING -> APPROVAL_WAITING;
            case APPROVAL_RESOLVED -> APPROVAL_RESOLVED;
            case CONCLUSION -> RUN_CONCLUSION;
            case ERROR -> RUN_ERROR;
            case EXECUTION_FINISHED -> RUN_FINISHED;
        };
    }
}
