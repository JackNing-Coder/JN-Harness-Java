package com.jn.harness.protocol.sse;

import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;

import java.util.LinkedHashMap;
import java.util.Map;

/** 内部 AgentEvent 到外部协议事件的统一映射器：负责类型映射、执行标识关联与序号承载。 */
public class ProtocolEventMapper {

    public String externalType(AgentEventType internalType) {
        if (internalType == null) {
            return "unknown";
        }
        return switch (internalType) {
            case EXECUTION_STARTED -> "run.started";
            case PLANNING -> "step.planning";
            case MODEL_REQUEST -> "model.request";
            case MODEL_DELTA -> "text.delta";
            case TOOL_CALL -> "tool.call";
            case TOOL_RESULT -> "tool.result";
            case EVIDENCE_REFERENCE -> "evidence.reference";
            case APPROVAL_WAITING -> "approval.waiting";
            case APPROVAL_RESOLVED -> "approval.resolved";
            case CONCLUSION -> "run.conclusion";
            case ERROR -> "run.error";
            case EXECUTION_FINISHED -> "run.finished";
        };
    }

    public ProtocolEvent toProtocolEvent(AgentEvent event) {
        if (event == null) {
            return null;
        }
        String executionId = event.executionId();
        long seq = event.seq();
        String externalType = externalType(event.type());
        Map<String, Object> data = new LinkedHashMap<>();
        if (event.payload() != null) {
            event.payload().forEach((key, value) -> {
                if (key != null && value != null) {
                    data.put(key, value);
                }
            });
        }
        putIfPresent(data, "executionId", executionId);
        putIfPresent(data, "seq", seq);
        putIfPresent(data, "sessionId", event.sessionId());
        putIfPresent(data, "tenantId", event.tenantId());
        putIfPresent(data, "agentId", event.agentId());
        putIfPresent(data, "traceId", event.traceId());
        putIfPresent(data, "internalType", event.type() == null ? null : event.type().name());
        long timestampMillis = event.timestamp() == null ? System.currentTimeMillis() : event.timestamp().toEpochMilli();
        putIfPresent(data, "timestampMillis", timestampMillis);
        String eventId = eventId(executionId, seq);
        return new ProtocolEvent(eventId, seq, executionId, event.sessionId(), event.tenantId(), event.agentId(),
                event.traceId(), externalType, event.type() == null ? "" : event.type().name(),
                timestampMillis, data);
    }

    public static String eventId(String executionId, long seq) {
        return executionId + ":" + seq;
    }

    public static long parseSeq(String lastEventId, String expectedExecutionId) {
        return ProtocolEvent.parseSeq(lastEventId, expectedExecutionId);
    }

    private static void putIfPresent(Map<String, Object> data, String key, Object value) {
        if (key != null && value != null) {
            data.put(key, value);
        }
    }
}
