package com.jn.harness.common.event;

/** Agent 执行过程事件类型。 */
public enum AgentEventType {
    EXECUTION_STARTED,
    PLANNING,
    MODEL_REQUEST,
    MODEL_DELTA,
    TOOL_CALL,
    TOOL_RESULT,
    EVIDENCE_REFERENCE,
    APPROVAL_WAITING,
    APPROVAL_RESOLVED,
    CONCLUSION,
    ERROR,
    EXECUTION_FINISHED
}
